# SwordBridge

SwordBridge deposits VIVO publications into a **DSpace 9.2** repository through SWORD v2.
The repository is described by a target profile, and people sign in with their account on that
repository. One repository per deployment. Runs on any Linux host with Java 21 and PostgreSQL.

* Connect a repository: [`docs/connecting-a-dspace.md`](docs/connecting-a-dspace.md)
* Operate it: [`docs/runbook.md`](docs/runbook.md)
* VIVO button: [`vivo-theme/`](vivo-theme/README.md)

## Build, test, run

```bash
export JAVA_HOME=<JDK 21>
mvn test                                   # unit tests, no external services

export DEPOSIT_DB_OWNER_USER=… DEPOSIT_DB_OWNER_PASSWORD=… DEPOSIT_DB_USER=… DEPOSIT_DB_PASSWORD=…
mvn verify -DskipITs=false                 # + integration tests on PostgreSQL deposit_service_test

mvn -DskipTests package
java -jar target/swordbridge-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
# http://localhost:8095/deposit      the wizard (sign in with a repository account)
# http://localhost:8095/api/...      the REST API (HTTP Basic; CSRF token from GET /api/csrf)
```

Integration tests run only against a database whose name ends in `_test` (`ItDatabaseGuard`).
`DEPOSIT_DEV_PASSWORD` enables the dev user `dev` (development and tests only).

## Database roles

The audit trail (`deposit_event`) is append-only: a row trigger refuses UPDATE and DELETE, and the
service connects as a role that cannot TRUNCATE or drop the trigger.

| Role | Settings | Can |
|---|---|---|
| owner | `DEPOSIT_DB_OWNER_USER`, `DEPOSIT_DB_OWNER_PASSWORD` | owns the tables; runs Flyway at startup |
| runtime | `DEPOSIT_DB_USER`, `DEPOSIT_DB_PASSWORD` | only what the service does |

* `db/migration/afterMigrate.sql` re-grants the runtime role after every migration: `deposit`
  SELECT/INSERT/UPDATE, `deposit_file` SELECT/INSERT/UPDATE/DELETE, `target_pause`
  SELECT/INSERT/DELETE, `deposit_event` **SELECT/INSERT only**. A new table needs a line there.
* `AuditTrailGuard` refuses to start if the runtime role is a superuser, a member of the owner, or
  can TRUNCATE/UPDATE/DELETE `deposit_event` (`deposit.audit.require-append-only`, default true).
* Create the runtime role once: `CREATE ROLE deposit_app LOGIN NOINHERIT PASSWORD '…';`

## Signing in

People sign in with their **DSpace account** (email and password, LDAP included).

* The service checks the details against the profile's `restApi` (`/security/csrf`, `/authn/login`,
  `/authn/status?embed=eperson`) and logs the DSpace token out at once. Only who the person is
  (`DSpaceAccount`) is kept in the session; the password and token never are.
* Depositor id: `dspace:<target>:<EPerson uuid>`.
* Deposits go through the profile's **service account**, On-Behalf-Of the person's EPerson email,
  because retries, polling and the VIVO write-back run long after the person has left.
* At most 5 failures per account and 30 per client address in 15 minutes. Behind a proxy, set
  `server.forward-headers-strategy`.
* `/api/**` takes the same accounts over HTTP Basic. `/deposit/help` is public.

## Who may deposit a publication

Only a publication's **VIVO authors**, their **proxies** and **library staff** (`AuthorshipPolicy`).

* **Author:** the account matches a `foaf:Person` author by vCard **email** or **ORCID iD**
  (`eperson.orcid` vs `vivo:orcidId`). Where EPersons carry no ORCID, the VIVO profile must hold the
  account's email.
* **Proxy:** `deposit.authorization.proxies` maps an account to VIVO people
  (`"[dept-admin@ou.edu]": [https://vivo…/individual/per123]`).
* **Staff:** `deposit.authorization.staff-logins` may deposit anything and act on any deposit.
* Checked on the start page, at draft creation, and again at submit against VIVO's current authors.
  The basis is stored in `authorized_as` and audited. Drafts from a raw API record are staff-only.

## Credentials

The service holds only service credentials (each repository's SWORD account, VIVO's read and
write-back accounts). Profiles hold a reference, never the secret:

| Reference | Where |
|---|---|
| `env:PREFIX` | variables `PREFIX_USERNAME`, `PREFIX_PASSWORD` (systemd credentials, container secrets, a Vault agent) |
| `file:/path` | a `USERNAME=…` / `PASSWORD=…` file, mode 600 (local development) |

Both are read on every call, so a rotated password takes effect at once. A credential that cannot be
read pauses the target. Anything else is refused.

## Files and drafts

* **Uploads:** allowlisted by extension *and* leading bytes, MD5 recorded, per-file cap from the
  profile (`maxFileSizeMb`), and per deposit at most `deposit.uploads.max-files` (20) and
  `deposit.uploads.max-total-size` (2GB). Rate limiting belongs on the reverse proxy.
* **At rest:** staged files live under `deposit.staging-dir` (mode 700), which must be on an
  encrypted volume.
* **Retention** (hourly worker sweep): files are deleted on SUBMITTED or WITHDRAWN; an idle draft
  loses its files after `deposit.staging-retention` (7d) and the depositor is asked to upload again;
  files no deposit can send are removed after an hour. Deposits being sent or awaiting staff keep
  their files.
* **Abandoned drafts:** a draft untouched for `deposit.drafts.expire-after` (90d; `0` = off) is
  withdrawn, releasing its publication and DOI. Nothing was sent, so this is local.

## Deposit wizard

Server-rendered pages under `/deposit` that work without JavaScript: start (from a VIVO publication
link) → Details → Authors → Files → Licence and permission → Check and submit → status; plus My
deposits, Hidden deposits, Help and Withdraw.

* Starting takes a GET (shows what VIVO holds) and a POST (creates the draft); starting again resumes it.
* Every step saves what was entered, even with errors.
* Finished deposits can be hidden from My deposits (a flag, never a deletion) and restored.
* Built to WCAG 2.2 AA: one `<h1>`, linked error summaries, `aria-invalid`/`aria-describedby`,
  move-up/down author ordering, 44 px targets, reflow at 320 px, a session-timeout warning
  (`wizard.js`, the only script), and a strict CSP with no inline script or style.
* Repository choices come from the profile: collections the depositor may submit to (asked
  On-Behalf-Of them), `metadataOnly` deposits, and a `fallbackLogin` account for researchers with no
  account or no collection (who it is for is stored in `fallback_for` and written to the item's
  provenance).

## VIVO connector

`deposit.vivo.base-url`, `namespace` and `credential-ref` (an account with `USE_SPARQL_QUERY_API`)
turn it on; without `base-url`, `publicationUri` drafts return 503.

* `POST /api/sparqlQuery` with `email`, `password` and `query` as **form fields**, POST only. Any
  login failure is a 401. VIVO logs a failed login's password at DEBUG: keep that logger above DEBUG.
* The URI must sit directly in the namespace (local name `[A-Za-z0-9._-]`) and reaches queries only
  through `VALUES`. Three small queries (record, authors, subjects) avoid row multiplication.
* Authors follow VIVO's own editors (person, name-only vCard, organization), ordered by `vivo:rank`.
  Dates are cut to `vivo:dateTimePrecision`; volume, issue and pages come from `bibo:*`.
* Tests run the real queries with Apache Jena against `src/test/resources/fixtures/vivo-sample.ttl`.

## Handle write-back (ARCHIVED → LINKED)

Once the repository archives a deposit, `VivoLinkWriter` adds a VIVO web-page link ("Full text in
<name>", `deposit.vivo.link-label`) exactly as VIVO's own editor would, through `/api/sparqlUpdate`
into `vitro-kb-2` with `deposit.vivo.update-credential-ref` (`USE_SPARQL_UPDATE_API`). It reuses an
existing vCard, derives node URIs from the publication and address, and treats an existing link to
the same address as done. A deposit whose source is not a VIVO publication is skipped once
(`link_skipped_reason`); VIVO being down is retried by the worker.

## Staff and operator tools

Staff (`deposit.authorization.staff-logins`) get `/deposit/staff`: each repository connection with
**Pause** / **Resume**, deposits by state, **Failed: needs a person** (Try again), **Stuck part-way
through sending** (Continue sending; normally empty, the worker resumes these after
`deposit.worker.lease`), and **Waiting to retry**. A deposit's status page shows staff its full audit
trail. The same actions are under `/api/staff/…`, `/api/targets/{id}/…` and
`/api/deposits/{id}/retry|continue|reopen|history`. Every action is audited; retrying and continuing
are refused while the target is paused.

## Metrics and alerts

`/actuator/prometheus` answers only the scrape account `deposit.metrics.credential-ref` (HTTP Basic);
`/actuator/health` is public. Label values are target ids, states, error classes, operations and
outcomes, never personal data.

| Metric | |
|---|---|
| `deposit_deposits{target,state}` | deposits by state, zeros included |
| `deposit_state_duration_seconds{target,state,to}`, `deposit_state_oldest_age_seconds` | time in each state |
| `deposit_retries_total`, `deposit_failures_total{error_class,outcome}`, `deposit_retries_due` | retries, failures, queue depth |
| `deposit_target_requests_seconds{target,operation,status}` | SWORD latency and status codes |
| `deposit_target_paused`, `deposit_target_pauses_total`, `deposit_vivo_links_total`, `deposit_logins_total`, `deposit_gauges_refreshed_seconds` | also |

Database gauges refresh every `deposit.metrics.refresh` (30s). Alert rules with runbook links are in
`ops/prometheus/swordbridge.rules.yml`; test them with:

```bash
cd ops/prometheus
podman run --rm -v "$PWD":/rules:ro,Z -w /rules --entrypoint /bin/promtool \
  docker.io/prom/prometheus:v3.5.0 test rules swordbridge.rules.test.yml
```

## DSpace 9.2 behaviour the code depends on

* A wrong password is **403**, not 401. The adapter re-probes the service document without
  On-Behalf-Of: also refused means a bad credential (target **paused**), otherwise the depositor
  lacks rights (permanent).
* Every SWORD error document is a **500**, so a 500 is `AMBIGUOUS` and is reconciled before any
  retry: files and completion against the ORE Statement, entry creation against the depositor's
  items in the collection (matched on `dcterms:source`; one match adopted, several go to staff).
* Status comes from the **ORE** Statement; the Atom one can be malformed.
* A reviewer rejection returns the item to the workspace. It becomes REJECTED only when two polls
  `deposit.rejection-confirm-after` apart agree; staff can reopen a wrong one.
* DSpace percent-decodes `filename` and mangles `filename*`, so file names are percent-encoded.
* The receipt keeps one value per dcterms term; check stored metadata through the REST API.
* **DOI duplicate check:** public items through discovery (exact comparison of normalised DOIs, as
  the field is tokenised), plus the depositor's own items in any state (Col-IRI listing On-Behalf-Of,
  then each receipt's `dcterms:identifier`). Lenient for drafts, strict on submit.
* The crosswalk sends the DOI as `dcterms:identifier` and nothing else there; map it with
  `swordv2-server.simpledc.identifier = dc.identifier.doi`. The Slug goes to `dc.identifier.slug`.

## Layout

| Package | What |
|---|---|
| `domain` | `PublicationRecord`, `DepositState` (state machine), `Doi` |
| `target`, `target.swordv2`, `target.dspace` | `DepositTarget`, profiles and registry; SWORD v2 client; DSpace specifics |
| `crosswalk` | `YamlCrosswalk` + `crosswalks/dspace-dc.yaml` |
| `service` | `DepositService` (orchestration), `DepositRepository` (guarded transitions + audit), `DepositWorker`, `OperatorService` |
| `files` | `FileStaging` |
| `auth`, `authz` | DSpace sign-in, login throttle, metrics scrape account; `AuthorshipPolicy` |
| `credentials` | `env:` and `file:` credential references |
| `vivo` | VIVO reader and link writer |
| `web`, `api` | wizard and staff pages; REST API |
| `metrics`, `logging` | Micrometer meters and gauges; log redaction |
