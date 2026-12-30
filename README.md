# BusyStack CardDAV Server

Development branch for a standalone service. No official release or
full protocol qualification is available yet.

## Build

Use Temurin 25, Docker and the checked-in Maven wrapper. The GitHub workflow
verifies the candidate archive, source and Maven hashes in scripts/stage-common.sh.
For a local prepublication build, extract that verified Maven archive to an
empty directory and export its absolute path as BUSYSTACK_DAV_STAGE. Use
`./mvnw -Dmaven.repo.local="$(mktemp -d)" clean verify`, then run
`bash scripts/package.sh` in a clean checkout. A release build requires
published common coordinates with the staging variable unset.

## Candidate installation

On Linux AMD64 with Docker and Compose v2.24.4 or newer, extract the verified
distribution, run `sha256sum -c SHA256SUMS` and `docker load -i image.tar.gz`.
Copy image.env to .env. Configure BUSYSTACK_PUBLIC_BASE_URL and BUSYSTACK_ISSUER
with the same HTTPS URL without a trailing slash. Keep any URL prefix intact
at your TLS reverse proxy. Set BUSYSTACK_DATABASE_PASSWORD_FILE and
BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE to absolute paths outside this directory
with separate, randomly generated passwords. Use a private directory and allow
the container users to read their mounted secrets. Keep the Compose project
and volumes separate from any other service. The database has no published port.

Run `docker compose up -d --wait`. The HTTP port binds to loopback on
8083. Readiness checks the application and database.
OIDC is disabled by default. Treat database and secret backups as sensitive.
Do not use this development candidate for production data.

To initialize an empty installation run the following offline command from the bundle directory.

`docker compose run --rm initialization --spring.main.web-application-type=none --busystack.issue-initialization-code=true`

Use the single-use code at /setup within 15 minutes. Register a passkey, complete verification, and issue a named application password from the account page. Use the displayed username and application password over HTTPS.

## Resource paths and scope

Start at `/.well-known/carddav` or `/dav/` relative to the configured base.
Request DAV:current-user-principal, then CARDDAV:addressbook-home-set.
Use extended MKCOL at `/dav/addressbooks/{account UUID}/{book}/`. One vCard
occupies each member. Submitted vCard 3.0 and 4.0 bytes are retained independently
of the field index. Reports and GET are bounded separately. The current owner
profile has no cross-account grants. The implementation is under qualification.
