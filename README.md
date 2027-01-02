# BusyStack CardDAV Server

Development branch for a standalone service. No official release or
full protocol qualification is available yet.

The [conformance matrix](docs/conformance.md) maps behavior to tests and records open qualification work.

## Build

Use Temurin 25, Docker and the checked-in Maven wrapper. The GitHub workflow
verifies the candidate archive, source and Maven hashes in scripts/stage-common.sh.
For a local prepublication build, extract that verified Maven archive to an
empty directory and export its absolute path as BUSYSTACK_DAV_STAGE. Use
`./mvnw -Dmaven.repo.local="$(mktemp -d)" clean verify`, then run
`bash scripts/package.sh` in a clean checkout. A release build requires
published common coordinates with the staging variable unset. Configure
Maven server ID `busystack-release` with authenticated read access to
the GitHub Packages registry of busystack/dav-server-common. Keep Maven
credentials in private settings outside the checkout.

## Candidate verification and updates

The source version is the direct Maven project version. Packaging requires
Python 3.11+, a clean checkout and an empty target/candidate directory.
The packager refuses to overwrite an existing archive. It checks the common
library SHA-256, executable coordinates, SBOM, image ID, non-root user,
source revision and distribution inventory. It writes one Linux AMD64
archive, a machine-readable receipt and checksums to target/candidate.
The packaged restart, restore and browser gates consume that archive.
Only a successful job uploads a candidate.

Verify the Actions ZIP digest from the run, then inspect the receipt and
SOURCE. To repeat acceptance, check out that exact commit, place the ZIP
contents in target/candidate, verify the inventory there, set unique numeric
GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT values, and run
the following commands from that checkout.

```bash
bash scripts/verify-package.sh
bash scripts/verify-browser.sh direct
bash scripts/verify-browser.sh root
bash scripts/verify-browser.sh proxy
```

Each browser run uses a fresh deployment. The proxy mode starts a pinned
nginx container with a trusted TLS upstream and the original request URI.
The other two modes exercise the packaged TLS connector directly.
Use disposable isolated volumes. The scripts remove their own fixtures.

Before an update, stop all writers, back up the private deployment and
rehearse a restore. Keep the old bundle and configuration. Load and verify
the new bundle into a separate directory. Preserve the Compose project
name, database, volumes, service URL and secret paths. Start with
`docker compose up -d --wait` and verify a known resource. A failed
migration requires investigation. Recover from the backup into an
isolated project if rollback requires the old schema.

A staged receipt is for development. For production, first obtain owner
approval for integration and publish the exact common release. Clear the
stage variable, build the integrated source from an empty authenticated
cache and compare the embedded common checksum to the published JAR.
Repeat all acceptance and retain the source ID, workflow run, ZIP digest,
image ID, executable, SBOM and archive hashes. An unstaged receipt alone
cannot prove registry origin. Requalify any changed source or artifact.
Promote the verified archive intact only after release approval. Publish
the version tag at the tested commit and the exact included image. Stop
on an existing conflicting tag or asset. Record the registry manifest
digest separately from the local image ID. Never retag latest or move a
published version.

## Candidate installation

On Linux AMD64 with Docker and Compose v2.24.4 or newer, extract the verified
Actions ZIP and verify the outer SHA-256 using the independent CI record.
Run `sha256sum -c SHA256SUMS`, then extract the single Linux tarball into
an empty directory. In that directory repeat `sha256sum -c SHA256SUMS` and
then verify the loaded image with Python 3.9 or newer.

```bash
docker load -i image.tar.gz
. ./image.env
python3 scripts/image-config.py --verify "$BUSYSTACK_APPLICATION_IMAGE"
```

`image.id` contains the SHA-256 of the image configuration, including layer
digests. Docker may display an index or manifest digest as the local image
ID. The verifier reads the saved configuration in that case. Stop on any
verification failure. Keep the outer candidate.json receipt for update and audit.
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

`bash scripts/initialize.sh`

Use the single-use code at /setup within 15 minutes. Register a passkey, complete verification, and issue a named application password from the account page. Use the displayed username and application password over HTTPS.

## Resource paths and scope

Start at `/.well-known/carddav` or `/dav/` relative to the configured base.
Request DAV:current-user-principal, then CARDDAV:addressbook-home-set.
Use extended MKCOL at `/dav/addressbooks/{account UUID}/{book}/`. One vCard
occupies each member. Submitted vCard 3.0 and 4.0 bytes are retained independently
of the field index. Reports and GET are bounded separately. Owners can share
books with local accounts and groups as described below. The implementation is under qualification.

Copy an address book to a direct child of your home with COPY. Depth 0
copies the book and properties without contacts. The default recursive
copy preserves current objects, properties and indexed values with a new
sync history and a private owner ACL. MOVE renames an owned book in its
home and retains grants and change history. Use Overwrite F to protect an
existing destination. Nested address books are rejected.

### Representation requests and queries

Use `Accept: text/vcard;version=4.0` or `version=3.0` to select a GET
representation. Omitting Accept preserves the original version. The
address-data selector inside REPORT defaults to version 3.0. Request 4.0
explicitly for group membership and extended N or ADR components. A
downgrade that would discard those fields fails with a 415 response and
the supported-address-data-conversion condition. Multiget reports that
error on the affected member so the other contacts remain available.

For v4 text identifiers, send `UID;VALUE=text:client-1`. The default UID
type requires an absolute URI. Existing stored cards remain readable as
submitted. Repair legacy malformed fields before copying or moving a book.
Use the original version to retain CLASS, PID source mappings, conversion
metadata and other fields without a lossless mapping. See the
[conversion table](docs/conformance.md#address-data-and-query-decisions).

Request supported-collation-set on either the book or a member. Omission
and the special identifier `default` select `i;unicode-casemap`. The
`i;ascii-casemap` collation folds only ASCII letters. Query requires a
Depth header. Multiget requires Depth 0 and one or more local DAV:hrefs.
The writable addressbook-description is returned on explicit selection.
The supported media types, collation set and maximum size are protected.

## Offline backup and isolated restoration

Keep this bundle with its checksums. The tarball preserves script permissions. Stop every application process and job,
including other hosts. Leave the private database running. In the deployment
directory run `bash scripts/backup.sh /private/backup` with a new path.
Protect the archive, checksums, configuration and original secrets
together. Resume the source with `docker compose up -d --wait`.


Restore trusted backups only. Create an isolated project with fresh volumes,
the same image and configuration, and a separate loopback port. Keep the
application stopped. Run `docker compose up -d --wait database`, then
`bash scripts/restore.sh /private/backup`. Any error requires investigation
before startup. Never retry on a partially populated target. Restore rotates
epochs, disables accounts and removes previous browser sessions, passkeys,
DAV credentials and authorizations. Normal restart retains them. Verify the
identity of each operator before running offline recovery. For a local user
provide a private replacement password file to the local recovery command.
It refuses an active Compose application and uses a temporary owner-only
file under the container's private /tmp mount. Stop other hosts separately.

```sh
bash scripts/recover-local.sh alice < /private/password
```

Externally managed accounts require independent verification of the exact
issuer and immutable subject against trusted records. Restore that provider
and the original client configuration. Run this command with every server
process still stopped. The command fails on a different binding.

```sh
docker compose run --rm --no-deps -T initialization \
  --spring.main.web-application-type=none --busystack.recover-external-account=true \
  --busystack.recovery-username="$ACCOUNT" --busystack.recovery-issuer="$ISSUER" \
  --busystack.recovery-subject="$SUBJECT"
```

Leave unverified accounts disabled. Start the service, sign in through the
appropriate method, enroll new passkeys and issue new application credentials.
The external recovery operation never sets a password. It requires a fresh
provider login. Check a known resource and its properties with a new device.
Check that the pre-restore device credentials are rejected.

## Packaged browser qualification

After packaging and the isolated restore test, run `bash scripts/verify-browser.sh`
on a disposable Linux Docker host with GITHUB_RUN_ID and GITHUB_RUN_ATTEMPT
set to unique numeric identifiers. The test uses its own database, private
test CA, TLS listener under /team and Chromium with a virtual CTAP2 authenticator.
It exercises setup, passkey enrollment and returning sign-in, account creation
and disabling, Basic and Digest credential issuance and independent revocation,
and resource creation, retrieval and deletion. It rejects both a human login
password and a browser session as DAV authentication. The local phase runs with no provider configured.

## Principal discovery and property expansion

Use an authenticated PROPFIND for DAV:current-user-principal and
DAV:principal-collection-set. The directory is at `/dav/principals/` relative
to the configured service prefix. Only visible principals participate in
property discovery and display-name search. Membership is read for each
request. The principal collection supports principal-match with DAV:self.
Reports on a resource support DAV:expand-property and
DAV:acl-principal-prop-set. Nested properties resolve within the configured
origin and the authorized resource tree. External references never trigger
an HTTP request. Expansion has a 16-level nesting bound and a 10,000-response
work bound in addition to the shared XML response budget.

## Address book sharing

The owner can replace the grant list with ACL on an address book. Send an
ordered DAV:acl with up to 1,000 DAV:ace entries, each naming a distinct
account or group by canonical principal URL. Use DAV:grant containing a
DAV:read privilege and optionally DAV:write. An empty ACL removes all
explicit shares. The owner retains the protected all privilege. Contact
resources inherit these grants. Write permits editing contacts and writable
properties. Only the owner may delete the book or change the ACL.

Administrators create groups and add or remove users by username on the
administration page. A member discovers shared books by requesting Depth 1
on their own home. Use the returned owner URL without rewriting its path.
Direct and group access combine, and recipients see only their applicable
entries and the protected owner entry. An ACL or relevant group change
invalidates sync cursors. Restart with an empty token on DAV:valid-sync-token.
A removed recipient gets 404 even when presenting an earlier cursor.

## HTTPS, application credentials and OAuth

The default loopback listener is for a trusted HTTPS reverse proxy.
For a TLS connection to Tomcat use the bundled tls.yaml overlay. Use a
DNS hostname for BUSYSTACK_PUBLIC_BASE_URL. Set the following absolute
paths in the operator's private environment and use
`COMPOSE_FILE=compose.yaml:tls.yaml` for all deployment commands.

| Setting | Value |
| --- | --- |
| BUSYSTACK_TLS_KEY_STORE | PKCS12 containing the private key and certificate chain for the public hostname |
| BUSYSTACK_TLS_PASSWORD_FILE | Separate password file without a trailing newline |
| BUSYSTACK_TLS_CA | PEM trust bundle for the readiness check |
| BUSYSTACK_DAV_DIGEST_ENABLED | Set to true to offer SHA-256 Digest, disabled by default |

Mount files read-only for UID 10001. Keep keys and secrets outside the
bundle, with directory traversal limited to operators. The health check
verifies the hostname and trust chain. Keep a private upstream connection
and preserve the exact encoded path, prefix and query string through the
proxy. Never rewrite a Digest request target. Use one Digest instance.
The verifier is equivalent to a credential for its realm. Protect database
access and backups accordingly. Basic credentials use the account name and
a separate application password. Digest uses the generated per-device login
and secret. Issue them after MFA and revoke them separately on the account
page. A human login password cannot authenticate DAV.

Register public clients at /admin/oauth-clients using a stable client ID,
name and exact redirect URIs. Use authorization code with S256 PKCE,
unpredictable state, scope `dav` and explicit consent at /oauth2/authorize.
Exchange the code at /oauth2/token with client_id, redirect_uri, code and
code_verifier. Use the opaque access token as Bearer on this service only.
It lasts ten minutes and is bound to the configured public URL plus /dav.
Serialize refresh requests, replacing the stored pair atomically. Each
rotation invalidates the old access token. A spent refresh token invalidates
the family. Sign in again after an ambiguous response or after thirty days.
Use /oauth-grants to revoke access and /admin/audit to review the last 100
security events after recent MFA. Neither scope nor registration grants
administrative rights. For an issuer under /team map
`/.well-known/oauth-authorization-server/team` at the HTTPS proxy to
`/team/.well-known/oauth-authorization-server`. Use configured values
for other prefixes. Do not derive the issuer from request headers.

## Optional upstream identity

The second browser phase starts a disposable Keycloak 26.8.4 realm with a
different DNS name, trusted test CA and randomly generated users and secrets.
The realm fixture is generated by qualification/keycloak/configure.py.
It keeps the packaged service, database and HTTPS path from the standalone
phase and then restarts the application while the provider is stopped.

For an installation that needs OIDC, register a confidential authorization
code client with S256 PKCE and one exact redirect URI formed by appending
`/login/oauth2/code/upstream` to BUSYSTACK_PUBLIC_BASE_URL. Enable
`busystack.oidc.enabled` explicitly, set `busystack.oidc.issuer` to the
provider's exact HTTPS realm issuer, and set `busystack.oidc.client-id`.
Supply `busystack.oidc.client-secret` in the private configuration tree
mounted at /run/secrets. Configure the indexed `busystack.oidc.allowed-users`
list with subject, username and display-name for each permitted new user.
Names and email do not select existing accounts. Keep the allowlist empty
if only explicit linking should be available. No realm role grants local
administration.

A signed-in user with recent local MFA can link from Security. The link
retains the account ID and existing passkeys, removes local password
sign-in and revokes earlier access. The server discards upstream tokens.
Provider logout or disablement does not push an immediate revocation here.
Set `busystack.oidc.maximum-authentication-age` from PT1M to PT24H
(default PT24H, fixture PT5M). Linked and provisioned accounts need fresh
upstream authentication after that interval. During an outage independent
local accounts remain available. Use local account disabling for immediate
local revocation. Restore or recover the exact issuer and subject before
using the external account recovery procedure.
