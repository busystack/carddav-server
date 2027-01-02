# CardDAV implementation and test matrix

This tracks the development candidate. A row maps an obligation to a test
and describes its scope. Use the CI run for the exact commit as the pass
record. The coordinated evidence binds results to each application, common JAR and POM digest.

Run `./mvnw clean verify` with the staged common repository as described in
the README. `AddressBooksIT` runs an HTTPS server at /team with
PostgreSQL 18.6 and local application credentials.
The separate package tests load the built image. The browser fixture uses
a trusted test CA, Chromium, virtual WebAuthn and a single TLS connector.
For each fresh Compose project the browser runner starts without a provider,
then adds the pinned Keycloak realm. CI runs it at the HTTPS origin root,
directly at /team and through nginx at /team. The proxy verifies the upstream
TLS chain and name, preserves the request URI and sets a fixed Host header.
The root and proxy jobs require exact issuer, authorization and token URLs and
the CardDAV 308 destination at the origin.
All three check absolute current-user-principal hrefs and run the browser,
device credential, local PKCE and real-provider scenarios independently.

[Machine-readable requirements matrix](requirements.tsv) links stable requirement IDs to
test methods. TEST_DEFINED identifies an executable assertion. A particular source
revision must supply its own Surefire and Failsafe results and common artifact pin.

The DAV root, principal collection, individual principal, address book
namespace, home, book and contact expose classes 1 and 3 and the access-control
token on OPTIONS. Only the book advertises the ACL method and
synchronization report. The HTTPS test
`accessControlDiscoveryCoversTheDavNamespaceWithoutExtendingAclWrites`
checks this distinction under RFC 3744 §7.2. Class 2 locking is outside the
selected profile. Clients use strong ETags and conditional writes.

The XML tests model the privilege tree separately from production code.
Anywhere DAV:write appears it aggregates write-properties, write-content,
bind and unbind. The leaves are abstract. A card cannot contain child
resources. A writer may remove a card from a shared book but cannot remove
the book from the owner’s home. A server administrator has no implicit
access to another person’s address books. The owner’s protected ACE
and inherited card grants participate in readback and principal reports.
The ACL method replaces only the book’s editable grants. It rejects deny,
inversion, protected or inherited ACEs and unsupported grant combinations
before deleting the old grants.

Principal matching and href expansion can traverse books outside the
request target. Their card queries compare the book’s current access epoch
with the epoch used to check access. Revocation closes that view even
when the same reader is subsequently granted access again. The regression
test pauses between discovering a book and using that decision to resolve
a later contact, then checks a fresh grant independently.

The root and address book namespace expose membership and read-only
discovery. The home permits member creation through extended MKCOL.
A missing parent in the actor’s namespace fails PUT with 409. A foreign
unavailable parent gives 404. The controller rejects unexpected entities
on GET, HEAD, COPY, MOVE, DELETE and OPTIONS, and partial PUT has no
replacement semantics. Permission checks precede conditional evaluation,
including collection MOVE. Incoming XML honors HTTP charset and BOM
precedence. Optional foreign command subtrees do not change the meaning
of recognized selectors.

## Reading the requirements matrix

The VC3 and VC4 identifiers map the two wire grammars and conversion
directions to the independent fixtures in
`src/test/resources/vcard-profile.tsv`. Each fixture supplies a complete
property line and one of three expected outcomes. An equals sign retains
the entire line, a replacement line specifies the target representation,
and 415 requires the named conversion precondition. The fixture adapter
supplies required fields and group kind for MEMBER. It checks exact source
round trips, incompatible VALUE overrides, missing mandatory properties,
duplicate singleton behavior, and the expected conversion result before
accepting a fixture. A 415 applies to that particular combination of fields,
parameters and values. For example, BDAY with a full date maps to v3 while
a partial birthday cannot be represented.

New cards require CRLF after every content line, including END. Older stored
cards with LF or no final terminator remain readable, searchable and eligible
for conversion. RFC 2426 §4 permits separate optional groups on BEGIN and END
and one or more CRLF after each. A projection retains the groups. The v4
grammar has no grouped envelope, so conversion of such a card returns 415.

The [IANA vCard Elements registry](https://www.iana.org/assignments/vcard-elements/)
dated 13 January 2026 has 50 property names, 27 parameter names and
13 value types. The VC4, VCP and VCT rows cover those three sets. The
generated wire cases exercise each enumerated kind, grammatical gender,
phone, relationship, address type, phonetic system and skill level. They
also check the required web or mail reference and preference rules when
a contact offers several methods under RFC 8605 §2.1.

VCP entries describe shared parameter rules. For each property, the
parameter list identifies field-specific rules. Explicit VALUE must agree
with the declared grammar. The general RFC 9554 metadata parameters,
repeatable-field ordering and extension parameters also apply within their
own scope. Fields with undocumented extension semantics are preserved
without guessing their meaning. Extension values with declared scalar
types are checked. PROP-ID is scoped by property name. ALTID, PID,
CLIENTPIDMAP and pronunciation relationships are checked across the card.

CARD entries trace the HTTPS dispatcher, method-specific resource rules,
reported properties, transaction boundaries and failure paths. The
shared library matrix also applies to authentication, directory reports,
validators, XML processing and synchronization. TEST_DEFINED rows identify
versioned assertions. Only corresponding executed cases with the same
source and artifact identities count toward qualification.

## Class 3 review

The selected profile is RFC 4918 §§18.1 and 18.3. The Appendix F review
covers the following wire-level changes in addition to the method rows.

| Requirement | Server behavior and verification |
| --- | --- |
| F.1 allprop, include and finite depth | The named selector tests cover hidden live properties and explicit inclusion. PROPFIND on a collection accepts 0 and 1 and rejects infinity with propfind-finite-depth. The traversal depth is ignored for contacts and individual principals. CardDAV REPORT retains its explicit Depth requirements. |
| F.1 path forms, error documents and UTF-16 | The Class 3 HTTPS test uses tagged absolute paths, both URI forms in Destination, a UTF-16 BOM overriding the media charset and a UTF-16BE request. Failing conversion, property update and recursion tests inspect the individual error elements. |
| F.2 resource URLs | Multiget resolves same-origin paths against the public URL. Responses use absolute hrefs and suppress duplicate entries for each canonical URL. External links yield isolated failures without dereferencing them. A successful slashless collection request includes Content-Location. |
| F.2 property persistence and authorization | The Class 3 test verifies inherited language, nested namespaces, mixed whitespace, writable displayname, HTTP date format and transfer behavior. It rejects nested XML on displayname and addressbook-description before applying a change. A legacy propertybehavior entity gives 415. The conditional tests check permission errors before stale conditions. |
| F.3 namespaces and request headers | Depth does not propagate request preconditions to members. Collection hierarchy is independent of the request spelling. The obsolete source property is absent. The application emits no 102, Status-URI, lock timeout or multistatus redirect entries. |
| F.1–F.3 locking | Neither LOCK nor UNLOCK is in the selected method set. Sections 6–7, 9.10–11 and the locking changes in Appendix F apply to the separate Class 2 profile. |

The application implements SHA-256 Digest and limits Basic to protected
transport. The TLS-enabled integration suite uses separate application
credentials, a disposable CA and a real Digest client. Packaged standalone
and federated runs verify discovery for both credential types on seven
resources. A deployment may disable the Digest challenge. The Basic
profile uses the same DAV resource implementation and access decisions.
Do not send Basic credentials in plaintext.

## Address data and query decisions

`Contact` keeps unfolded field syntax separate from submitted octets. ez-vcard
0.12.3 checks the mandatory core model. Inline XML uses the bounded DAV
XML parser. A nested v3 AGENT uses a separate card parse with an optional
nested UID and a maximum of eight nesting levels. Because ez-vcard can use a raw
property after issuing a warning, `VCardValues` validates wire types independently
on admission. Its `types` table gives the default followed by permitted alternatives.
The Java model is never serialized over authoritative data. BCP 47 checks
cover syntax, reserved extended-language positions, grandfathered forms
and duplicate variants or singleton keys. They preserve the original
spelling without requiring a particular dated subtag registry. Each projected
cross-version request converts the whole object first. A 415 member failure has
its own href and error. It does not discard results for other contacts.

RFC 2426 §2.3 and RFC 6350 §5.2 restrict comma lists of predefined
values to N, NICKNAME, ADR and CATEGORIES. An escaped comma or the
fractional part of a legacy time is part of one value. An explicitly
typed extension obeys its declared scalar grammar. Earlier stored numeric
lists remain searchable by individual value. Legacy integers can exceed
the v4 signed 64-bit limits. A conversion must reject that overflow.

SOURCE protocol contexts must agree with the URI scheme. HTTP and LDAP
also cover HTTPS and LDAPS respectively. Private extension contexts pass
through without interpreting the protocol. Geo URIs follow RFC 5870 §§3.3–3.4.
Validation compares WGS84 angles as decimals without rounding. The latitude
and longitude integer parts allow two and three digits respectively, including
leading zeroes. Unknown coordinate reference systems remain opaque and cannot
be converted to a v3 coordinate pair.

| Source field or parameter | v3 to v4 | v4 to v3 |
| --- | --- | --- |
| VERSION, FN, N, ADR | Place VERSION first. Keep formatted text, group, order and components. Pad omitted trailing name and address components. | Preserve ordinary components. Add an empty structured name only if absent. Reject extended components. |
| UID | Carry the identifier using VALUE=text. | Convert URI delimiters to text escapes. Check identity after parsing. |
| NICKNAME, EMAIL, TITLE, ROLE, ORG, CATEGORIES, NOTE, PRODID | Preserve each occurrence and its escaped value. | Same, subject to the parameter rules. |
| URL, SOURCE, IMPP, FBURL, CALADRURI, CALURI | Retain URI with v4 comma escaping. | Undo URI comma escaping. |
| BDAY, REV | Convert complete ISO dates and times to basic syntax. Reject fractional seconds or a date-only revision. | Accept complete dates and times. Mark a birthday with time as date-time. Reject partial or textual birthdays. |
| TEL | Keep telephone text. | Keep text or simple tel URI number. Reject unsupported URI schemes and parameters. |
| PHOTO, SOUND, LOGO | Map typed URI media. An inline image or sound can become a data URI when its media signature agrees. | Mark URI media with VALUE=uri and retain compatible subtypes. |
| LABEL | Combine one matching formatted label and address within a group when delivery types and languages agree. Reject ambiguous or unpaired labels. | Restore a separate formatted address label when its association is unambiguous. |
| GEO | Map latitude and longitude to a geo URI, removing excess leading zeroes while keeping all fractional digits. | Map coordinate pairs with implicit or explicit WGS84. Reject altitude, uncertainty and other URI information. |
| TZ | Convert signed HH:MM offsets to the v4 basic form. Preserve textual zones. | Restore the colon and explicit text type. Reject a zone URI. |
| KEY | The v3 default is binary. Inline binary requires ENCODING=b. Only explicit text maps to VALUE=text. | The v4 default is URI. Only explicit text maps to VALUE=text in v3. |
| CHARSET, ENCODING | Accept UTF-8 in the HTTP Content-Type. Reject inline CHARSET and conflicts between ENCODING=b and VALUE. | Neither parameter is allowed on a v4 property. |
| CLASS, NAME, PROFILE, SORT-STRING, MAILER, AGENT, CAPURI | Reject conversion. No lossless target mapping is implemented. | Outside the common mapping. |
| KIND, MEMBER, RELATED, CLIENTPIDMAP, JSPROP, all other non-X properties outside the allowlist | Reject conversion. | Reject conversion. |
| TYPE, PREF, LANGUAGE | Preserve supported tokens and language. Map TYPE=pref to PREF=1. Reject obsolete ADR type values. | Preserve supported tokens and language. Only rank 1 (1 or 01) on ADR, TEL, EMAIL, IMPP, FBURL, CALURI or CALADRURI maps to TYPE=PREF. |
| PID, ALTID, JSCOMPS, SORT-AS and other unhandled non-X parameters | Reject conversion. | Reject conversion. |
| X- properties and parameters | Preserve occurrences and parameter lists when escaping is compatible. | Preserve literal carets, reject embedded quotes or line breaks that v3 cannot encode. |

RFC 4770 §3 permits only TYPE parameters on v3 IMPP, including extension tokens.
For calendar links RFC 2739 §2.3 and verified erratum 7914 identify the default
with TYPE=PREF. CAPURI retains this marker in v3 and has no registered v4 mapping.
For v3 EMAIL the optional PREF flag follows the email type. A v4 EMAIL with
multiple distinct types cannot preserve them all in that representation.
Every output is re-admitted in the target grammar before computing its validator.
[Verified RFC 6350 corrections](https://www.rfc-editor.org/errata/rfc6350)
include 3086 (alternative ANNIVERSARY text), 3484 (no offset on truncated
times), 3845 and 3846 (comma escaping in URIs). Both published and corrected
URI examples remain readable. See also RFC 6352 §5.1.1, RFC 2425 §5.8.4,
RFC 2426 §§3–4, RFC 6350 §§3–6 and Appendix A, and RFC 9554 §§2–3.

The contact_values rows retain their source values. Query performs a full scan
under the book lock and uses each decoded component or list item for comparison.
A negated text match applies after checking the complete list for that occurrence.
The tests distinguish escaped delimiters from actual delimiters and preserve a
data URI as one value. Query correctness does not rely on SQL collation.

A book transfer checks legacy contacts before replacing any destination.
A 207 response identifies invalid source members. This service chooses atomic
failure because copying an incomplete book over an existing one would lose
contacts. Depth 0 COPY has no descendant work.

## Shared requirements

| Reference and decision | Implementation and observable result | Executable evidence |
| --- | --- | --- |
| [RFC 9110 §§8,13](https://www.rfc-editor.org/rfc/rfc9110), [RFC 4918 §10.4](https://www.rfc-editor.org/rfc/rfc4918#section-10.4) | AddressBooks, HttpConditions and DavIf evaluate validators and token conditions. A stale write returns 412 without publication. | isolatedBooksPreserveOriginalVcardsAndRejectUidConflicts |
| RFC 4918 §§8,9.1,9.2,13,14 | AddressBooks, DavXml and PropertyUpdate handle namespace-qualified properties, ordered changes and per-property failures. A protected update rolls back sibling changes. | negotiatedRepresentationsAndOrderedPropertyChangesPreserveTheSource |
| [RFC 5689 §3](https://www.rfc-editor.org/rfc/rfc5689#section-3) | ExtendedMkcol applies ordered set operations atomically. A bad property prevents creation. OPTIONS includes extended-mkcol. | extendedCollectionCreationCommitsAllPropertiesOrNone |
| [RFC 3744 §§3–9](https://www.rfc-editor.org/rfc/rfc3744), [RFC 5397 §3](https://www.rfc-editor.org/rfc/rfc5397#section-3) | PrincipalDirectory, DavAcl and AddressAccess resolve current user, visible principals, owner and group grants. Unreadable resources give 404. The supported ACL subset is positive grants with protected owner. | grantsAreAtomicAndRevocationFencesAccessAndContinuations |
| [RFC 3744 §9.3](https://datatracker.ietf.org/doc/html/rfc3744#section-9.3) | PrincipalDirectory.MemberMatch and AddressBooks traverse authorized collection members, excluding the target itself. A reader matching current-user-principal differs from the owner. Depth is 0 or omitted. Access after revocation returns 404. | grantsAreAtomicAndRevocationFencesAccessAndContinuations, common IdentityMigrationsIT.memberMatchesUseLocalPrincipalPropertiesAndReturnTheGroupItself |
| [RFC 3253 §3.8](https://www.rfc-editor.org/rfc/rfc3253#section-3.8), RFC 3744 §9 | ExpandProperty and PrincipalDirectory restrict expansion to local authorized hrefs. Principal search requires Depth 0. | expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch |
| [RFC 6578 §§2–3](https://www.rfc-editor.org/rfc/rfc6578) | SyncWindow and AddressBooks fix the through revision across retries. 207 includes a 507 response when another page is needed. Revoked readers cannot resume. | retryAfterConcurrentDeletionUsesTheOriginalSnapshot, grantsAreAtomicAndRevocationFencesAccessAndContinuations |
| RFC 4918 §20.1, [RFC 7616 §§3,5](https://www.rfc-editor.org/rfc/rfc7616), [RFC 7617 §2](https://www.rfc-editor.org/rfc/rfc7617#section-2) | The current Digest profile uses RFC 7616, which obsoletes RFC 2617. DavDigest requires explicit enablement on HTTPS with separate SHA-256 credentials. Basic uses its own application secret. No MD5. Nonce state is process-local. | qualification/browser/passkeys.mjs, common DavDigestIT and SpringDigestIT |
| [RFC 6749 §4.1](https://www.rfc-editor.org/rfc/rfc6749#section-4.1), [RFC 7636 §4](https://www.rfc-editor.org/rfc/rfc7636#section-4), [RFC 9700 §4.14](https://www.rfc-editor.org/rfc/rfc9700#section-4.14) | OAuthConfiguration, OAuthManagementController and RefreshFamilyStore handle consent, code exchange, replacement of both tokens and grant revocation. Independently issued Basic and Digest access remains available. | authorizeNativeClient in qualification/browser/passkeys.mjs |
| Local and optional upstream sign-in | AccountHome and common identity services require local MFA, preserve the linked UUID, revoke previous credentials and check federation freshness. Browser cookies alone cannot authorize DAV. | scripts/verify-browser.sh and qualification/browser/passkeys.mjs |

## Address books

| Reference and decision | Implementation and observable result | AddressBooksIT method |
| --- | --- | --- |
| [RFC 6352 §§5–6](https://www.rfc-editor.org/rfc/rfc6352#section-5), [RFC 2426](https://www.rfc-editor.org/rfc/rfc2426), [RFC 6350 §§3,6](https://www.rfc-editor.org/rfc/rfc6350) | Contact validates a single UTF-8 card up to 1 MiB, with VERSION, FN and UID, plus N for 3.0. AddressBooks.put commits the submitted bytes, UID, extracted fields and change together. Duplicate or replaced UID gives 403 no-uid-conflict with an href. | isolatedBooksPreserveOriginalVcardsAndRejectUidConflicts, concurrentUidAndValidatorWritersCommitOnceAndRejectionsPreserveTheSnapshot |
| RFC 6352 §6 and RFC 4918 §§9.8–9.9 | AddressBooks locks both books in UUID order. Transfer rejection preserves the source and destination. | transfersDoNotLoseTheSourceOrOverwriteADifferentUid, collectionTransfersRespectDepthNamespacePropertiesAndGrantBoundaries |
| RFC 6352 §§6,8.4,10.4 | ContactQuery negotiates GET using Accept. Converted bytes have their own validator. Projection keeps the complete resource validator. address-data is a report element. | negotiatedRepresentationsAndOrderedPropertyChangesPreserveTheSource, groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator |
| RFC 6352 §§7,8.1,8.6,10.6 | Explicit PROPFIND advertises query, multiget and expansion on both resources. allprop omits special capabilities. Truncation includes a 507 response. | reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers |
| RFC 6352 §§8.3,8.6–8.7,10.5, [RFC 4790 §4.2](https://www.rfc-editor.org/rfc/rfc4790#section-4.2), [RFC 5051 §2](https://www.rfc-editor.org/rfc/rfc5051#section-2) | Contact.collate applies titlecase then compatibility decomposition per code point by default. ASCII folding changes only a–z. ContactQuery checks each property occurrence including group selectors, parameter lists, boolean tests, negation and the four match operations. Unsupported collations give 403 even without candidates. Query requires Depth, multiget requires 0. | groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator, reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers |
| [RFC 6868 §3](https://www.rfc-editor.org/rfc/rfc6868#section-3), [RFC 9554](https://www.rfc-editor.org/rfc/rfc9554), [RFC 9555](https://www.rfc-editor.org/rfc/rfc9555), [RFC 9982](https://www.rfc-editor.org/rfc/rfc9982) | Parameter matching decodes caret sequences. The original data and same-version projections preserve additional N and ADR components, PRONOUNS and JSCOMPS. The optional JSContact UID rule does not remove the CardDAV UID requirement. | groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator |
| [RFC 6352 §§5.1.1,8.7.2](https://datatracker.ietf.org/doc/html/rfc6352#section-5.1.1) | VCardConversion refuses downgrades that would drop group membership or extended name and address components. A conversion failure produces 415 with supported-address-data-conversion on GET or the individual DAV response. Other requested cards remain usable. | failedConversionsStayLocalToOneResponseAndKeepTheSourceIntact |
| [RFC 6350 §§5.3, 5.5, 5.9 and 6.7.7](https://www.rfc-editor.org/rfc/rfc6350#section-5.5) | VCardRules checks the preference range, positive PID components, source mappings including forward references, absolute mapping URIs and SORT-AS component counts. It compares source numbers independently of leading zeroes. | sourceIdentifiersAndPreferencesAreValidatedAcrossTheEntireCard |
| [RFC 9555 §§3.2–3.3](https://datatracker.ietf.org/doc/html/rfc9555#section-3.2), [RFC 9982 §6](https://www.rfc-editor.org/rfc/rfc9982) | ConversionMetadata checks quoted JSPTR, pointer escapes, conflicting paths, references inside standard arrays, compact JSON and unique object keys, JSCOMPS positions, separators and component counts after excluding the compatibility copies. A downgrade that would lose these fields fails with 415. This service preserves the metadata without applying a JSContact patch. | conversionMetadataSurvivesFoldingProjectionAndRejectedReplacement |
| [RFC 6350 §§5.4,6.6.5,10.1](https://datatracker.ietf.org/doc/html/rfc6350#section-5.4) | VCardRules checks UTF-8 and media version, counts alternate structured names by ALTID and requires group kind for MEMBER. Rejected replacements leave bytes, ETag and sync token unchanged. | mediaParametersAndCardinalityAreCheckedBeforeUpdatingTheVersion |

## CardDAV discovery and report decisions

These checks run with the same PostgreSQL and direct /team HTTPS fixture
as the address book table. Browser rows use the installed candidate.
Section numbers refer to [RFC 6352](https://datatracker.ietf.org/doc/html/rfc6352).

| Sections | Mechanism and operator-visible behavior | Verification |
| --- | --- | --- |
| §§1–3, 6.1, 8, 13 | AddressBooks advertises the addressbook token, extended MKCOL and supported reports. HTTPS is required on the public URL. The TLS profile exercises separate credentials and allows no human password for DAV. The discovery, privilege tree, entity handling and condition ordering checks run against the HTTPS endpoint. | collectionMetadataAndDiscoverySurviveCopiesAndRenames, reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers, passkeys.mjs |
| §§5.2, 6.3.1, 6.3.2.1 | Each address book is both a DAV collection and a CARDDAV addressbook. Only single address objects are accepted inside it. MKCOL and transfers into a nested location fail with addressbook-collection-location-ok. | collectionMetadataAndDiscoverySurviveCopiesAndRenames, collectionTransfersRespectDepthNamespacePropertiesAndGrantBoundaries |
| §§6.2.1–3, 8.3.1 | AddressBooks permits an international addressbook-description. It protects max-resource-size, supported-address-data and supported-collation-set. The values survive depth-infinity copy and rename. A failed update leaves the old description intact. Explicit selection retrieves these values, allprop omits them. | collectionMetadataAndDiscoverySurviveCopiesAndRenames |
| §§6.3.2.1–3 | VCardRules checks the media version. AddressBooks enforces size, one card, UID uniqueness and replacement restrictions. On a successful untransformed PUT the validator describes the whole resource. A converted GET has a separate strong validator and Vary Accept. | isolatedBooksPreserveOriginalVcardsAndRejectUidConflicts, mediaParametersAndCardinalityAreCheckedBeforeUpdatingTheVersion, negotiatedRepresentationsAndOrderedPropertyChangesPreserveTheSource |
| §§7.1.1–2, 9.3–4 | PrincipalDirectory exposes the current account's fixed addressbook-home-set on request and restricts search to visible principals. Accounts do not imply a contact. An unassigned principal-address is absent. | expandsOnlyAuthorizedHrefsAndRestrictsPrincipalSearch, passkeys.mjs |
| §§8.1–2, 8.6–7, 10.3–4 | Query and multiget are on books and members. Ordinary collections route principal and expansion reports. ContactQuery accepts address-data as a selector within DAV:prop. PROPFIND and propname never enumerate it. The response escapes XML character data. | reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers, groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator |
| §§8.3, 8.5, 10.5 | Both resources advertise two collations. Contact.collate accepts the special default identifier. An omitted identifier or default selects Unicode. Explicit empty, wildcard, non-ASCII or unknown identifiers give supported-collation. Unknown property names still participate in filters. | groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator, reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers |
| §§8.6.1, 8.7 | On truncation the extra 507 response does not consume a requested match. Multiget isolates missing and out-of-scope members from successful siblings and never dereferences their URLs. | reportDiscoveryPreconditionsAndLimitedQueriesOnBooksAndMembers, groupedFiltersProjectionAndExtendedVcardFieldsKeepTheWholeObjectValidator, failedConversionsStayLocalToOneResponseAndKeepTheSourceIntact |
| §§11, 13 and [RFC 6764 §6](https://datatracker.ietf.org/doc/html/rfc6764#section-6) | Direct root and proxy checks require the exact 308 CardDAV discovery URL. DNS records are operator-managed. The automated fixture does not exercise public DNS. | scripts/verify-browser.sh root and proxy |

## RFC 6352 errata

[The RFC Editor records](https://errata.rfc-editor.org/search/?rfc_number=6352)
were reviewed on 30 December 2026. Verified erratum 4784 corrects the
namespace in §10.4 to CARDDAV. AddressBooks and ContactQuery use that
namespace for address-data. Erratum 4610 is reported. Section 8.7 still
requires Depth 0 for addressbook-multiget despite the contradictory examples.
The grouped filter and projection test accepts Depth 0 and rejects Depth 1.
The report discovery test checks that address-data is absent from allprop.

The matrix uses E-prefixed verified errata from the RFC Editor catalogue.
Held or reported alternatives do not supersede published grammar. Rejected
changes are excluded. In particular, E8652 provides a quoted service name
example, and E8786 orders the address number and street references in the
JSCOMPS example. The tests verify both examples without applying JSContact
patches. RFC 9982 registers the metadata and updates JSContact conversion.
It does not relax the CardDAV UID requirement.

## Recovery of an installed service

The restore script streams the archive, structural validation, credential
invalidation, and epoch rotation through one database transaction. It
requires the supported common history and CardDAV histories through V4
or V5. A failed producer never emits COMMIT. Before a successful restore,
the package test exercises both a truncated archive and a structurally
incomplete dump with valid checksums. Each failed restore must leave the
target empty. The successful path checks current contacts against their
latest history, restores the source metadata, and discards page tokens.
V5 also rotates the synchronization epoch on account disable, re-enable
and recovery. A restored revision number cannot resurrect an old token.


The root HTTPS browser job creates a contact and a namespaced property through
DAV. It stops the source application, backs it up, restores into a second
Compose project and checks the rotated recovery epoch and absence of
active accounts, credentials, sessions and OAuth authorizations. It
recovers two identities offline and reconnects the same Keycloak service
to the isolated project. The recovered browser scenario enrolls new
passkeys, checks exact content and properties with new credentials and
requires pre-restore credentials to remain invalid. The second identity
must still be unable to read the first identity's private resource.

## Limits and profile choices

The value index retains property occurrences including extensions. The
query tests compare a complete list of expected hrefs with matches from
a sparse parameter on 1,201 contacts. The final match lies beyond the
1,000-result response limit. The HTTPS test logs the measured elapsed
time and JVM memory limit and separately checks a broad query for 1,000
matches plus the 507 marker. One card is limited to 1 MiB and 4,096 fields.
The application reads result rows in batches of eight. Initial and
incremental synchronization support level 1. Higher traversal levels
are rejected. Completed revisions retain their history, while intermediate
pages expire after 24 hours.

Ordinary collections use discovery, ACL and expansion reports. CardDAV
query and multiget apply to address books and cards as allowed by RFC
6352 §8.2. The server does not assign address cards to login accounts.
A principal-address without a corresponding card is absent. Historical
data has no reliable resource creation timestamp, so the optional
creationdate value is left undefined. Content-Language is absent when
the representation has no HTTP language header. The DAV entities do
not implement scheduling, DeltaV version histories, jCard or a
JSContact endpoint. Browser and provider observations belong to their
separate packaged acceptance runs.
