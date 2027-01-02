#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 1 ]]; then
  printf 'Usage: %s ARCHIVE_PATH\nRestore requires a stopped application and an empty database.\n' "$0" >&2
  exit 2
fi
archive=$1
test -r "$archive"
test -r "$archive.sha256"
archive_directory=$(dirname -- "$archive")
archive_filename=$(basename -- "$archive")
# Bind the digest to this exact file. A sidecar for an unrelated file must fail.
(cd "$archive_directory" && sha256sum -- "$archive_filename") | cmp -s - "$archive.sha256"
running=$(docker compose ps --status running --services)
while IFS= read -r service; do
  if [[ "$service" == application ]]; then
    printf 'Stop the application before restoring; database must remain running.\n' >&2
    exit 2
  fi
done <<< "$running"
table_count=$(docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --tuples-only --no-align --set ON_ERROR_STOP=1 --command "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');")
if [[ "$table_count" != 0 ]]; then
  printf 'Restore target is not empty. Use an isolated, newly initialized database; this script does not delete existing data.\n' >&2
  exit 2
fi
# One server transaction covers schema, content, policy checks and credential
# invalidation. Emit COMMIT only after a successful pg_restore producer. EOF
# without COMMIT leaves an empty target, including on a truncated input.
{
  printf 'BEGIN;\nSET LOCAL ROLE busystack;\n'
  docker compose exec -T database pg_restore --exit-on-error --no-owner --no-acl \
    --file=- < "$archive" || exit 1
  cat <<'SQL'
SET LOCAL search_path = pg_catalog, public;
DO $recovery$
DECLARE
  affected integer;
  history text[];
BEGIN
  history := ARRAY(SELECT version::text FROM carddav_migrations.flyway_schema_history
                   WHERE version IS NOT NULL ORDER BY installed_rank);
  IF ARRAY(SELECT version::text FROM dav_common_migrations.flyway_schema_history
           WHERE version IS NOT NULL ORDER BY installed_rank) <> ARRAY['1']
     OR history NOT IN (ARRAY['1','2','3','4'],ARRAY['1','2','3','4','5'])
     OR EXISTS (SELECT 1 FROM dav_common_migrations.flyway_schema_history WHERE NOT success)
     OR EXISTS (SELECT 1 FROM carddav_migrations.flyway_schema_history WHERE NOT success) THEN
    RAISE EXCEPTION 'Unsupported migration history. Keep the application stopped.';
  END IF;
  IF EXISTS (SELECT FROM unnest(ARRAY[
       'accounts','system_state','installation_state','dav_credentials','user_credentials',
       'user_entities','account_recovery_codes','webauthn_ceremonies','external_identities',
       'browser_issuance_intents','browser_flow_state','login_throttle','security_audit',
       'oauth_refresh_families','oauth_refresh_tokens','oauth2_authorization',
       'oauth2_authorization_consent','oauth2_registered_client','spring_session',
       'spring_session_attributes','passkey_revocations','dav_principals','sharing_groups',
       'sharing_group_members','address_books','address_objects','contact_values',
       'contact_changes','contact_pages','address_grants','address_effective_access'
     ]) AS required(name) WHERE to_regclass('public.' || name) IS NULL) THEN
    RAISE EXCEPTION 'Required database objects are missing from this archive.';
  END IF;
  IF NOT EXISTS (SELECT FROM public.installation_state WHERE id=1)
     OR NOT EXISTS (SELECT FROM public.system_state WHERE id=1)
     OR EXISTS (SELECT FROM public.address_books b
         LEFT JOIN (SELECT book_id,max(revision) AS latest FROM public.contact_changes GROUP BY book_id) h
         ON b.id=h.book_id WHERE b.revision<>coalesce(h.latest,0))
     OR EXISTS (
         WITH latest AS (
           SELECT DISTINCT ON (book_id,name) book_id,name,content,etag,version,dead
           FROM public.contact_changes ORDER BY book_id,name,revision DESC
         )
         SELECT FROM public.address_objects a FULL JOIN latest l USING (book_id,name)
         WHERE (a.content,a.etag,a.version,a.dead) IS DISTINCT FROM (l.content,l.etag,l.version,l.dead)
     ) THEN
    RAISE EXCEPTION 'Inconsistent system state or contact history in backup.';
  END IF;
  UPDATE public.installation_state SET code_verifier=NULL,expires_at=NULL,failed_attempts=0,
      initialized=initialized OR EXISTS(SELECT 1 FROM public.accounts),
      welcome_completed_at=CASE WHEN initialized THEN now() ELSE welcome_completed_at END;
  IF history=ARRAY['1','2','3','4'] THEN
    -- Accepted predecessor archives predate the recovery trigger.
    DELETE FROM public.contact_pages;
    UPDATE public.address_books SET access_epoch=gen_random_uuid(),access_revision=revision;
  ELSIF (SELECT count(*) FROM pg_trigger WHERE tgenabled IN ('O','A') AND
         (tgrelid,tgname) IN (('public.system_state'::regclass,'address_recovery_state'),
                              ('public.accounts'::regclass,'address_account_state')))<>2 THEN
    RAISE EXCEPTION 'Missing or disabled synchronization reset trigger.';
  END IF;
  UPDATE public.system_state SET recovery_epoch = gen_random_uuid();
  GET DIAGNOSTICS affected = ROW_COUNT;
  IF affected <> 1 THEN
    RAISE EXCEPTION 'Expected exactly one system_state row';
  END IF;
  DELETE FROM public.dav_credentials;
  UPDATE public.accounts SET enabled=false, security_epoch=gen_random_uuid();
  UPDATE public.oauth_refresh_families SET revoked_at=COALESCE(revoked_at,now());
  DELETE FROM public.oauth2_authorization;
  DELETE FROM public.oauth2_authorization_consent;
  DELETE FROM public.user_credentials;
  DELETE FROM public.user_entities;
  UPDATE public.external_identities SET last_verified_at=timestamptz '1970-01-01 00:00:00+00';
  DELETE FROM public.browser_issuance_intents;
  DELETE FROM public.browser_flow_state;
  DELETE FROM public.spring_session;
  DELETE FROM public.account_recovery_codes;
  DELETE FROM public.webauthn_ceremonies;
  DELETE FROM public.login_throttle;
  INSERT INTO public.security_audit(action,outcome) VALUES ('DATABASE_RESTORE','SUCCESS');
END;
$recovery$;
COMMIT;
SQL
} | docker compose exec -T database psql --username postgres --dbname busystack \
      --no-psqlrc --quiet --set ON_ERROR_STOP=1
printf 'Restored database, disabled all accounts, changed recovery epoch, removed DAV credentials, passkeys and OAuth grants, and revoked refresh families.\n'
printf 'Keep every application instance stopped. Verify each user identity, then use the documented local or external offline account-recovery command to enable only that verified account. Later schemas require a reviewed recovery procedure.\n'
