# hmpps-arns-assessment-view-api

[![Ministry of Justice Repository Compliance Badge](https://github-community.service.justice.gov.uk/repository-standards/api/hmpps-arns-assessment-view-api/badge?style=flat)](https://github-community.service.justice.gov.uk/repository-standards/hmpps-arns-assessment-view-api)
[![Docker Repository on ghcr](https://img.shields.io/badge/ghcr.io-repository-2496ED.svg?logo=docker)](https://ghcr.io/ministryofjustice/hmpps-arns-assessment-view-api)
[![API docs](https://img.shields.io/badge/API_docs_-view-85EA2D.svg?logo=swagger)](https://arns-assessment-view-api-dev.hmpps.service.justice.gov.uk/swagger-ui/index.html)

## Description

A Spring Boot Kotlin service that maintains a PostgreSQL copy of sentence plan data from the ARNS Assessment Platform API (AAP-API) and serves it to consumers. It operates in two modes via Spring profiles:

- **API mode** (`api` profile): Always-on service that serves sentence plan data from the database to consumers.
- **Sync mode** (`sync` profile): K8s CronJob starts the app, it pulls sentence plan data from AAP-API into PostgreSQL, then exits.

The sync mode calls the Coordinator API to resolve OASys assessment PKs for each sentence plan, and queries AAP-API for assessments modified since the last sync window.

Creator display names are stored from the user name supplied with each AAP timeline creation event at ingestion time. User UUIDs remain the identity keys; display names are labels and are not guaranteed to represent the name used when the action originally occurred. Existing rows remain null until explicitly reprocessed. Incremental sync is not a complete backfill, and populating names on existing immutable snapshots requires a separate backfill decision.

Goals, steps, goal notes and agreements use snapshot-specific row IDs so the current plan and historical snapshots can store the same AAP item independently. Use `source_item_id` in `goal_vw`, `step_vw`, `plan_agreement_vw` and `free_text_vw` to correlate AAP items across versions. Agreement answer text has no AAP item UUID and its `source_item_id` is null. Reporting joins continue to use local row IDs; pre-existing IDs are unchanged by the migration but can change when a snapshot is rebuilt. The migration does not restore missing items.

For countersign outcomes, snapshot ingestion reads AAP content and timeline authorship as of the original version timestamp, not the later countersign event time. The event time still determines update ordering. Existing snapshots are not automatically repaired: equal-timestamp replays update associations only.

Source-system user IDs and authentication sources are also stored from those timeline actors and exposed in the reporting views as `created_by_source_user_id` and `created_by_auth_source`. Goals additionally expose `updated_by_source_user_id` and `updated_by_auth_source` from the same event used for the existing updater UUID. Source IDs are strings qualified by their authentication source (for example, `OASYS`, `HMPPS_AUTH` or `NOT_SPECIFIED`); they do not replace the AAP UUID keys. Missing source metadata stays null, including on existing rows until reprocessed. The existing sync-boundary reset workflow can repopulate eligible current-state rows, but does not enrich historical snapshots. No automatic historical backfill is performed, and consumer API responses are unchanged. Metadata reflects the stored user details returned by AAP at query time, not necessarily the identity details at the original action time.

## Repairing a historical snapshot

After deploying the new image and migrations, choose **discovery** to scan stored countersign snapshots or supply an **explicit target list** for individual snapshots. Both are dry-runs by default and produce the same review manifest format.

For an explicit list, identify affected rows in `sentence_plan_vw`. Prepare a JSON array with one entry per **plan UUID** (`id`) and positive **version**, copying each `updated_at` exactly (including fractional seconds):

```json
[
  {
    "planId": "00000000-0000-0000-0000-000000000001",
    "version": 1774776600000,
    "expectedUpdatedAt": "2026-03-29T01:30:00Z",
    "originalIncrementedAt": "2026-03-29T01:30:00"
  }
]
```

For events other than `AWAITING_DOUBLE_COUNTERSIGN`, `COUNTERSIGNED`, `DOUBLE_COUNTERSIGNED` and `REJECTED`, supply the exact `originalIncrementedAt` from the Coordinator event, as a local date-time without `Z` or an offset. Do not reconstruct it from `updated_at`: a daylight-saving gap can change the time. If the original timestamp is unavailable, do not repair that snapshot. The four countersign outcomes use the original version time and can omit `originalIncrementedAt`. Current state (`version = -1`), queue replay and the sync-boundary reset are not part of this repair.

Run the deployed image as a **separate one-off Kubernetes Job**. Reuse the deployment's service account, environment and secret references, but not its Service selector labels. Set `restartPolicy: Never` and `backoffLimit: 0`. Keep the image entrypoint, and mount the input and a protected writable volume for the output so the manifest survives the Job. Inject `SNAPSHOT_REPAIR_FINGERPRINT_KEY` from a Secret containing a Base64-encoded random key of at least 32 bytes. Use the same key and image configuration for preview and apply. The fingerprints cover stored and proposed content without revealing plan text or source user details; keep the manifest private because it still contains identifiers.

```yaml
args:
  - --spring.profiles.active=snapshot-repair
  - --snapshot-repair.input=/repair/targets.json
  - --snapshot-repair.output=/repair/proposed.json
  - --snapshot-repair.limit=25
```

Dry-run is the default. It writes a new manifest file (an existing file is never overwritten) and does not change snapshots. Review each entry's snapshot ID, cutoff and proposed adds, updates and removals. For every removal you intend to allow, copy its exact `item` from the `REMOVE` change into that entry's `approvedRemovals` array. If any removal should not happen, leave the entire entry out of the apply manifest. Legacy agreement details did not preserve the answer key, so ambiguous old detail rows are listed as `legacy-details` removals rather than assumed to be the same as a particular answer. Compare the stored data in an authorized environment before approving those removals.

For **discovery**, omit `--snapshot-repair.input` and add `--snapshot-repair.discover=true`. Each Job scans one page of at most `--snapshot-repair.limit` stored positive-version `AWAITING_DOUBLE_COUNTERSIGN`, `COUNTERSIGNED`, `DOUBLE_COUNTERSIGNED` and `REJECTED` snapshots, ordered by snapshot UUID. It reads the stored timestamps and uses the original version cutoff. It does not look for snapshots missing from the database, and it writes only snapshots with changes to the review manifest.

Check the `Snapshot repair discovery` log summary even if the manifest has no entries. If `hasMore=true`, start the next Job with `--snapshot-repair.after-snapshot-id=<lastScannedSnapshotId>` and a new output path. The continuation is the last candidate scanned, not the last manifest entry, and advances past failed candidates too. A nonzero exit means some candidates failed: use their logged plan IDs, versions and timestamps for an explicit-list dry-run after checking the cause and refreshing `updated_at` if needed. `hasMore=false` means the cursor reached the end of the currently eligible rows, not that every preview succeeded. This is a live scan; start a fresh scan to catch rows added or made eligible behind the cursor. Do not apply a manifest with no entries.

For apply, run a new Job with `--snapshot-repair.mode=apply` and `--snapshot-repair.input=/repair/approved.json` pointing to the reviewed manifest; omit `--snapshot-repair.output`. The Job re-fetches and validates the historical data, then checks the exact target and proposal under the snapshot lock. A stale snapshot, changed source or changed diff requires a fresh dry-run, not a manifest edit. Apply replaces only agreements and their answer text, goals and their steps, notes and related areas. It preserves identifiers, snapshot metadata and current state.

The profile does not run migrations, scheduled sync or the Coordinator queue listener. Each snapshot is processed independently and has a Job log outcome. Any failure makes the Job exit nonzero; a dry-run manifest still contains successfully previewed entries, and any successful applies remain committed. Retry only the affected entries after reviewing their outcomes. Split larger batches into separate files (default limit 25, configurable up to 500; input files must be at most 8 MiB).

## Local Development

### Prerequisites

- Docker
- Java 25
- Gradle

### Running the application

Start all services with live reload:

```bash
make dev-up
```

To pull the latest images:

```bash
make update
```

To stop all services:

```bash
make down
```

### Services

All services run on an internal Docker network. Only the Assessment View API is exposed to the host.

| Service | Port | Description |
|---------|------|-------------|
| Assessment View API | 8080 (exposed) | This service |
| Coordinator API | 8080 (internal) | OASys PK lookups |
| AAP API | 8080 (internal) | Assessment data source |
| HMPPS Auth | 9090 (internal) | OAuth2 token provider |
| PostgreSQL | 5432 (internal) | Database (user: `root`, password: `dev`) |

### Spring Profiles

| Profile | Purpose |
|---------|---------|
| `api`   | API server mode — serves consumer endpoints |
| `sync`  | Sync mode — pulls data from AAP-API then exits (no web server) |
| `dev`   | Local development overrides (devtools, local auth URL, debug logging) |
| `test`  | Test overrides (fast shutdown, show SQL) |

Profiles are combined as **mode + environment**:

|  | Deployed (K8s) | Local dev | Test |
|---|----------------|---|---|
| **API** | `api`          | `api,dev` | `api,test` |
| **Sync** | `sync`         | `sync,dev` | `sync,test` |

## Testing

Unit and integration tests are split into separate Gradle tasks. Unit tests (`src/test/**/unit/`) verify isolated logic with no external dependencies — all collaborators are mocked. Integration tests (`src/test/**/integration/`) verify service behaviour with external dependencies mocked using tools like WireMock.

```bash
make test              # all tests (unit + integration)
make unit-test         # unit tests only
make integration-test  # integration tests only
make lint              # run linter
make lint-fix          # run linter and auto-fix
```

Tests run inside the Docker Compose container, connecting to the compose postgres instance. Start `make dev-up` before running tests.

## CI/CD

GitHub Actions workflows in `.github/workflows/`:

| Workflow | Trigger | Purpose |
|----------|---------|---------|
| `pipeline.yml` | Push to any branch | Runs unit tests, integration tests, helm lint. On `main`: builds docker image and deploys to dev. |
| `deploy_to_env.yml` | Called by pipeline | Deploys to a specific environment |
| `security_owasp.yml` | Scheduled (weekdays) | OWASP dependency vulnerability scan |
| `security_codeql_actions_scan.yml` | Scheduled (weekdays) | CodeQL static analysis |
| `security_veracode_pipeline_scan.yml` | Scheduled (weekdays) | Veracode pipeline security scan |
| `security_veracode_policy_scan.yml` | Scheduled (weekdays) | Veracode policy security scan |

## Common Kotlin Patterns

Many patterns have evolved for HMPPS Kotlin applications. Using these patterns provides consistency across our suite of
Kotlin microservices and allows you to concentrate on building your business needs rather than reinventing the
technical approach.

Documentation for these patterns can be found in the [HMPPS tech docs](https://tech-docs.hmpps.service.justice.gov.uk/common-kotlin-patterns/).
If this documentation is incorrect or needs improving please report to [#ask-prisons-digital-sre](https://moj.enterprise.slack.com/archives/C06MWP0UKDE)
or [raise a PR](https://github.com/ministryofjustice/hmpps-tech-docs).