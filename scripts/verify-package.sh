#!/usr/bin/env bash
set -euo pipefail
umask 077
dir=$(mktemp -d)
python3 scripts/candidate.py --extract "$dir"
cd "$dir"
sha256sum -c SHA256SUMS
docker load -i image.tar.gz
set -a
source image.env
set +a
test "$(docker inspect --format '{{.Id}}' "$BUSYSTACK_APPLICATION_IMAGE")" = "$(cat image.id)"
export BUSYSTACK_PUBLIC_BASE_URL=https://localhost/team BUSYSTACK_ISSUER=https://localhost/team
export BUSYSTACK_DATABASE_PASSWORD_FILE="$dir/service" BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE="$dir/admin"
openssl rand -hex 32 > service
openssl rand -hex 32 > admin
chmod 0444 service admin
chmod 0755 scripts/init-db.sh
export COMPOSE_PROJECT_NAME="bscarddav${GITHUB_RUN_ID:?}${GITHUB_RUN_ATTEMPT:?}"
original="$COMPOSE_PROJECT_NAME"
cleanup() {
  docker compose -p "$original" down -v --remove-orphans
  docker compose -p "${original}restore" down -v --remove-orphans
  rm -rf -- "$dir"
}
trap cleanup EXIT
sql() { docker compose exec -T database psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d busystack "$@"; }
docker compose up -d --wait --wait-timeout 180
sql <<'SQL'
INSERT INTO public.accounts(id,username,display_name) VALUES ('00000000-0000-4000-8000-000000000001','fixture','Example');
INSERT INTO public.dav_credentials(id,account_id,label,verifier,expires_at) SELECT gen_random_uuid(),id,'test','fixture',now()+interval '1 day' FROM public.accounts;
INSERT INTO public.address_books(owner_id,name,display_name) SELECT id,'sample','Contacts' FROM public.accounts;
INSERT INTO public.address_objects(book_id,name,uid,content,version,etag)
  SELECT id,'a.vcf','a',E'BEGIN:VCARD\r\nVERSION:4.0\r\nUID:a\r\nFN:Alice\r\nEND:VCARD\r\n'::bytea,'4.0','"v1"' FROM public.address_books;
INSERT INTO public.sharing_groups(id,name,created_by) SELECT gen_random_uuid(),'Readers',id FROM public.accounts;
INSERT INTO public.address_grants(book_id,principal_id,writable,position)
  SELECT b.id,g.id,false,0 FROM public.address_books b CROSS JOIN public.sharing_groups g;
UPDATE public.address_books SET revision=2;
UPDATE public.address_objects SET dead='<prop xmlns="DAV:"><label xmlns="urn:restore">original</label></prop>'::bytea;
INSERT INTO public.contact_values(card_id,ordinal,property,value)
  SELECT id,0,'FN','Alice' FROM public.address_objects;
INSERT INTO public.contact_changes(book_id,revision,name,content,etag,version,modified_at,dead)
  SELECT book_id,1,name,convert_to(replace(convert_from(content,'UTF8'),'Alice','Old'), 'UTF8'),'"v0"',version,modified_at,null
    FROM public.address_objects
  UNION ALL
  SELECT book_id,2,name,content,etag,version,modified_at,dead FROM public.address_objects;
SQL
snapshot() {
  sql <<'SQL'
SELECT encode(sha256(convert_to(jsonb_build_array(
  (SELECT jsonb_agg(a) FROM public.address_books a),
  (SELECT jsonb_agg(a) FROM public.address_objects a),
  (SELECT jsonb_agg(a) FROM public.address_grants a),
  (SELECT jsonb_agg(a ORDER BY revision) FROM public.contact_changes a),
  (SELECT jsonb_agg(a) FROM public.contact_values a)
)::text,'UTF8')),'hex');
SQL
}
before=$(snapshot)
[[ "$before" =~ ^[a-f0-9]{64}$ ]]
epoch=$(sql -c 'SELECT recovery_epoch FROM public.system_state')
docker compose restart application
docker compose up -d --wait --wait-timeout 180
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" = "$epoch"
docker compose stop application
bash scripts/backup.sh "$dir/snapshot"
export COMPOSE_PROJECT_NAME="${original}restore"
docker compose up -d --wait --wait-timeout 180 database
bash scripts/restore.sh "$dir/snapshot"
test "$(sql -c 'SELECT count(*) FROM public.dav_credentials')" = 0
test "$(sql -c 'SELECT count(*) FROM public.accounts WHERE NOT enabled')" = 1
test "$(sql -c 'SELECT recovery_epoch FROM public.system_state')" != "$epoch"
test "$(sql -c 'SELECT count(*) FROM public.address_objects')" = 1
docker compose up -d --wait --wait-timeout 180
test "$(snapshot)" = "$before"
echo "Packaged startup, restart and isolated restore passed."
