# Phase 1: Critical Security and Backend Correctness

**Status: PARTIAL. Phase 1 is not complete.** The Phase 1 acceptance gate has not
passed, so work must not proceed to Phase 2.

## 1. Summary

Started Phase 1 on branch `codex/phase-1-security-hardening` from a clean `dev`
working tree. The supplied audit was compared with the repository's newer
authoritative backend findings register. Implemented credential-file exclusion,
refresh rotation correction, wallet/IP rate limits, authenticated metrics access,
removal of fabricated staking growth, streaming request-size enforcement, and
accurate OpenAPI operations. The acceptance gate remains closed pending
credential-owner actions and production proxy verification. A deterministic
yield-service regression test now verifies pending status and immutable balances
across repeated reads.

## 2. Audit findings addressed

- **F-01 (BLOCKED):** Ignore rules are effective and sensitive files are no
  longer tracked at HEAD. Gitleaks found candidates in reachable history and
  local key files; validity/ownership must be confirmed before rotation.
- **F-02 (PASS):** Normal sequential refreshes no
  longer fail merely because a prior token in the family was revoked. The
  compare-and-set still detects a reused or concurrently consumed token and
  revokes the family.
- **F-03 (PASS):** Removed the shared
  `global:all` limiter bucket.
- **F-04 (BLOCKED for production verification):** Rate-limit keys use
  `X-Real-IP` only when the TCP peer (`request.local.remoteHost`) is an
  explicitly configured `InetAddress` in `TRUSTED_PROXY_IPS` (`trustedProxies.ips`);
  `X-Forwarded-For` remains ignored. Local tests (`TrustedProxyAddressTest`,
  `PriceRoutesTest`, `AuthRoutesTest`) verify spoofed XFF and untrusted peers
  cannot rotate buckets, IPv4/IPv6 canonicalization works, and invalid literals
  fall back to the peer IP without DNS lookups. Live VPS reverse-proxy
  verification is still required.
- **F-05 (PASS):** AI calls have per-wallet and
  per-IP minute and daily budgets on parsing, planning, and both streaming
  routes. Public prices now have per-IP minute and daily budgets.
- **F-07 (PASS for current implementation):** Removed scheduled compounded
  growth and new positions remain `PendingStake` without chain evidence. A
  deterministic H2 service test verifies status and balances stay unchanged
  across repeated reads. There is no reconciliation method or worker remaining;
  repeated reconciliation is therefore not applicable until one is introduced.
- **F-08 (PASS):** `/metrics` now requires an
  authenticated session. `/openapi` now returns a JSON OpenAPI document with
  routes, authentication, response codes, required headers, and disabled
  execution behavior.
- **F-10 (PASS):** Added a streaming receive
  transform that reads at most 64 KB plus one byte before rejecting an oversized
  body, independent of `Content-Length`.

The repository register maps related issues to CBR-006, CBR-009, CBR-010,
CBR-012, and CBR-013C. Several of those findings are marked for later phases in
that register; they are tracked here only where they overlap the supplied Phase
1 request.

## 3. Files created

- `backend-ktor/src/main/kotlin/com/letapay/backend/db/ExistingV1SchemaValidator.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/db/ExistingV1SchemaValidatorTest.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/middleware/TrustedProxyAddressTest.kt`
- `PRODUCTION_IMPLEMENTATION_TRACKER.md`
- `PHASE_1_SECURITY_HARDENING.md`
- `backend-ktor/src/test/kotlin/com/letapay/backend/service/YieldServiceHardeningTest.kt`

## 4. Files modified

- `.gitignore`
- `backend-ktor/src/main/kotlin/com/letapay/backend/service/AuthService.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/service/RefreshTokenHardeningTest.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/middleware/RateLimitPlugin.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/routes/AiRoutes.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/routes/PriceRoutes.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/routes/TransactionRoutes.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/routes/SwapRoutes.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/routes/YieldRoutes.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/ApplicationTest.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/Phase7Test.kt`
- `backend-ktor/src/test/kotlin/com/letapay/backend/PriceRoutesTest.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/plugins/Routing.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/plugins/Monitoring.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/model/yield/YieldModels.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/service/YieldService.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/service/CoinbaseService.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/db/MigrationRunner.kt`
- `backend-ktor/src/main/kotlin/com/letapay/backend/Application.kt`

Credential-like paths removed from the index: `.env.dev`, `.env.staging`,
`cmp-android/google-services.json`, both `keystores/*.keystore` files, and the
credential-bearing files under `secrets_demo/`. Local copies remain present.

## 5. Architectural decisions

- Refresh family revocation is based on reuse of the presented session row or a
  failed atomic compare-and-set, rather than the existence of any revoked
  ancestor in the family.
- AI limits are separate wallet-scoped buckets to bound provider-cost routes.
- Staking position state stays `PendingStake` until a verified chain receipt
  flow exists. No receipt verifier is implemented in this phase.
- Metrics require an authenticated session while the service remains on the
  existing listener.
- No key custody, signing, or transaction broadcast path was added.

## 6. Tests added

- Sequential refresh rotation regression coverage (two ordinary rotations,
  then reuse of the revoked original token).
- AI wallet-isolation test.
- Public price per-client budget test.
- Metrics authentication test.
- OpenAPI JSON and disabled-operation documentation test.
- Oversized body test with an unspecified content length.
- Yield service test proving pending status and unchanged principal/rewards
  across repeated position retrieval.
- Public-price tests for X-Forwarded-For spoof resistance and distinct Fly IP
  buckets.

## 7. Tests executed and build results

### External verification closure update (2026-12-17)

- **Repository state:** Verified current branch
  `codex/phase-1-security-hardening`, HEAD `ccbe49fabd5a14fe1049c6fd4698d3eabbd596ef`,
  and the five implementation commits through `ccbe49f` in first-parent
  sequence. The worktree was clean before this report update.
- **PostgreSQL 16:** Disposable `postgres:16` container, random database, and
  loopback-only host port passed the complete `MigrationRunnerPostgresTest`
  class: **14 tests passed, 0 failed, 0 skipped**. The suite verified migration
  execution, V1 baseline validation, missing/extra table and catalog drift,
  rollback, idempotency, advisory locking/checksum failure, and write isolation.
  The database and container were dropped/removed.
- **Redis:** Disposable `redis:7-alpine` container passed the guarded
  `explicit disposable Redis integration URL supports real commands` test with
  `REDIS_TEST_ALLOW_INTEGRATION=true`: **1 test passed, 0 failed, 0 skipped**.
  PING, set/get, TTL, increment, and cleanup commands were verified. The
  container was removed.
- **Fresh combined rerun:** A rerun of 132 backend tests reported
  **117 passed, 13 skipped, 2 failed** (without PostgreSQL/Redis opt-in):
  `AuthRoutesTest` refresh reuse and `Phase7Test` device-token deletion. Both
  failures passed when rerun in isolation, but the full-suite instability
  remains **BLOCKED** and must be cleared with a clean, repeatable rerun.
- **Detekt:** Verified PASS with an empty
  `backend-ktor/build/reports/detekt/detekt.txt`.
- **Spotless:** Verified PASS.
- **Assemble and fat JAR:** Verified PASS; the fat JAR and regular JAR were
  produced under `backend-ktor/build/libs/`.
- **Android:** BLOCKED. Local SDK variables and `local.properties` are absent.
  Repository requirements are `compileSdk=36`, `targetSdk=36`, `minSdk=21`.
  Verified SDK install: `/home/wolf/Android/Sdk` provides Android 36 and build
  tools 36.0.0. An online `:cmp-android:assembleDebug` run reached
  `processDemoDebugGoogleServices` but failed because the revoked
  `cmp-android/google-services.json` is intentionally absent. Do not substitute
  a placeholder or weaken the build.

### Current verified baseline & post-fix results

- **Starting state (verified):** Branch `codex/phase-1-security-hardening` at
  `073cb17` with uncommitted edits; Detekt failed with **83 weighted issues**
  (14 complexity/nesting/throws/return-count/jump findings + 69 `MaxLineLength`);
  `:backend-ktor:spotlessCheck`, `:backend-ktor:assemble`, and
  `:backend-ktor:buildFatJar` passed.
- **Fixes applied during continuation:**
  - Fixed `SchemaTableName` in `ExistingV1SchemaValidator.kt` from a regular
    `class` (which broke `Set` equality in `validateTableSet`) to a `data class`
    and added unit tests in `ExistingV1SchemaValidatorTest.kt`.
  - Hardened `isValidIpv4Literal` / `isValidIpv6Literal` in `RateLimitPlugin.kt`
    to reject out-of-range octets and non-hex IPv6 strings before `InetAddress.getByName`,
    and added IPv6/invalid-literal tests in `TrustedProxyAddressTest.kt`.
  - Moved `TRUSTED_PROXY_IPS` in `docker-compose.prod.yml` from `agentkit-sidecar`
    to `ktor-backend`, and documented VPS firewall, proxy, worker lifecycle, and
    backup/recovery expectations in `deployment.md`.
  - Resolved all **83 Detekt findings** to **0** without disabling rules or
    weakening error handling (`MigrationRunner`, `ExistingV1SchemaValidator`,
    `CoinbaseService`, `Routing`, `DependencyInjection`, `AuthService`,
    `RateLimiterService`, `Monitoring`, `EnvLoader`, `YieldRoutes`, `SwapRoutes`,
    `TransactionRoutes`, `RateLimitPlugin`, and test files).
- **Earlier and current suite evidence:**
  - An earlier final rerun reported **132 total**: **119 passed**, **13 skipped**,
    **0 failures/errors**.
  - A fresh 2026-12-17 rerun reported **132 total**: **117 passed**, **13 skipped**,
    **2 failures**. The two failures were `AuthRoutesTest` refresh reuse and
    `Phase7Test` device-token deletion; each passed isolated rerun. Repeatable
    full-suite pass evidence is therefore still required.
    Note: an earlier run hit one transient failure on
    `AuthRoutesTest.reuse of rotated refresh token revokes the active token family`;
    both isolated `AuthRoutesTest` and the final full `--rerun-tasks` suite passed.
  - `:backend-ktor:detekt` — **PASS** (**0** weighted issues; down from 83 at handoff / 107 earlier).
  - `:backend-ktor:spotlessCheck` — **PASS**.
  - `:backend-ktor:assemble` (`distTar`, `distZip`) — **PASS** (desktop JAR collision
    between `:core:common` and `:core-base:common` resolved by `core-base-` prefix
    in `KMPCoreBaseLibraryConventionPlugin.kt`).
  - `:backend-ktor:buildFatJar` — **PASS**.
- **CodeScene review:** CodeScene CLI/MCP was unavailable in this session;
  earlier reported work improved `ExistingV1SchemaValidator` CodeScene health
  from 6.95 to 9.38, and this batch completed targeted complexity/nesting
  reductions across `MigrationRunner`, `CoinbaseService`, `DependencyInjection`,
  `Routing`, and `RateLimiterService`.
- **External verification status:**
  - **PostgreSQL 16 and Redis integration:** Docker and Docker Compose were
    available. PostgreSQL 16 completed 14/14 guarded tests, and Redis 7 completed
    1/1 guarded integration test. Both disposable resources were removed.
  - **VPS staging and Android:** still externally blocked as documented below.
  - **Root project / Android build:** `ANDROID_HOME` and `ANDROID_SDK_ROOT` are
    unset and `local.properties` is missing. Verify on an Android-configured host
    with `./gradlew --no-daemon check`.

## 8. Security implications

Several environment and key files tracked in prior commits have
non-placeholder-looking values or valid credential formats. Treat them as
potentially exposed until the credential owner verifies them. No values were printed. The affected paths
appear in reachable Git history (four to six commits per path in the inspected
repository). Rotate confirmed live secrets and signing keys, then arrange
history sanitization and coordinate the rewritten history with all clones. No
credentials were rotated and no history was rewritten.

### Credential inventory result

- **Requires owner review:** `.env.dev`, `.env.staging`, both Android signing
  keystores, `cmp-android/google-services.json`, the Firebase and Play service
  credential JSON files, `secrets_demo/APNAuthKey.p8`, `AuthKey.p8`,
  `match_ci_key`, `.match_password`, and `shared_keys.env`. Staging Firebase
  configuration in the tracked client source also contains a GCP API-key
  candidate and needs project-owner restriction/status review.
- **Confirmed examples/test data:** `secrets.env.template`,
  `secrets_demo/shared_keys.env.template`, and the temporary dotenv values in
  `EnvLoaderTest` are example/test fixtures. Gitleaks matches in the API docs
  are sample idempotency tokens. The match on `JwtKeyProviderImpl.kt` is the
  PEM parser's marker string; that source generates a random development key
  pair and contains no embedded private-key PEM.
- Redacted Gitleaks scans on the current working tree (`gitleaks dir . --redact`)
  reported **5** matches: 4 in `EnvLoaderTest.kt` (source + `bin/test` copy) and
  1 in `docs/API_REFERENCE.md` — all confirmed test/documentation fixtures.
  Revoked local private keys and service-account files are absent from the
  working tree and ignored by `.gitignore`.
- Redacted Gitleaks scans on Git history (`gitleaks git . --redact`) reported
  **85** matches across **48** commits (including `cmp-android/google-services.json`,
  `secrets_demo/` keys, `core/network/.../AppConfig.kt`, `JwtKeyProviderImpl.kt`
  PEM marker, `EnvLoaderTest.kt`, and `docs/API_REFERENCE.md`). **Historical Git
  cleanup has NOT been performed** and requires explicit repository-owner
  authorization before any history rewrite or force-push.
- `git ls-files` confirms the sensitive paths are not tracked at HEAD; the
  preserved local copies match `.gitignore`. Ordinary `git add` skips them.
  `git add -f` can override ignore rules. No Gitleaks pre-commit/CI enforcement
  was found, so the repository cannot prevent a deliberate force-add on its own.

### Rotation checklist

1. Credential owner classifies the env-file values, APNs/AuthKey files, CI
   signing material, Android signing keystores, and service configurations.
2. Revoke and replace every confirmed live API key, password, token, private key,
   signing credential, and certificate as appropriate.
3. Update deployment/CI secret stores and verify the replacement in a controlled
   environment before disabling old credentials.
4. Confirm mobile signing-key continuity and provider recovery options before
   rotating Android release or Apple signing keys.
5. After rotation, sanitize Git history with repository-owner coordination,
   then require fresh clones or carefully coordinated cleanup of existing
   clones and caches.
6. Verify the files remain ignored and untracked after local setup.

## 9. Remaining known issues and limitations

- The owner must classify potentially live credentials and authorize/coordinate
  rotation; no rotation or history rewrite was performed.
- Production Fly header overwriting, source IP behavior, multi-machine/shared
  Redis behavior, and direct private-network origin reachability have not been
  tested. Use the staging procedure below before treating F-04 as verified.
- Confirmed live credentials require owner action; no automatic rotation or
  shared-history rewrite was performed.
- Staking still lacks receipt reconciliation; pending positions are not proof
  of successful staking.

## 10. Acceptance criteria status

| Criterion | Status |
| --- | --- |
| Secret-like files are appropriately handled | PARTIAL (working tree clean: 5 fixture-only Gitleaks matches; 85 matches across 48 commits remain in Git history pending owner-authorized rewrite) |
| Refresh rotation supports multiple sequential requests | PASS (focused regression test) |
| Genuine token reuse is detected | PASS (focused regression test) |
| Rate limits are isolated between users | PASS (AI wallet-isolation route test) |
| AI and public price endpoints have abuse protection | PASS (abuse, wallet isolation, XFF resistance, IP bucket isolation, and price budget tests) |
| No artificial staking growth remains | PASS for current code; no reconciliation worker/method exists |
| Sensitive operational endpoints are protected | PASS (`/metrics` authentication and OpenAPI tests) |
| Request-size limits cannot be bypassed through chunked transfer | PASS (oversized body without declared length rejected) |
| Relevant automated tests pass | PARTIAL (fresh full rerun: 117 pass, 13 skipped, 2 failures; both failures pass isolated reruns. PostgreSQL 16 14/14 and Redis 1/1 pass against disposable resources) |
| Production proxy behavior verified | BLOCKED (live VPS staging verification required) |
| Security/correctness static-analysis findings resolved | PASS (`:backend-ktor:detekt` 0 issues; `:backend-ktor:spotlessCheck` PASS) |
| No critical Phase 1 issues remain | BLOCKED (credential owner and production proxy gates remain) |

## 11. Required external gates

1. Credential owner authorizes and coordinates Git history sanitization for the
   48 commits flagged by Gitleaks, then coordinates fresh clones across
   collaborators.
2. Deploy the branch to the target Linux VPS (`docker-compose.prod.yml` behind
   Nginx or Caddy TLS) with `TRUSTED_PROXY_IPS` set to the verified reverse-proxy
   peer address. From two independent external client IPs, exercise the public
   price limit; one IP must hit 429 while the other remains allowed. Repeat with
   spoofed `X-Forwarded-For` / `X-Real-IP` headers from one source and verify
   direct connections to `127.0.0.1:8080` cannot spoof `X-Real-IP`.
3. Run the guarded PostgreSQL 16 migration suite and disposable Redis test in an
   environment with Docker/disposable services.
4. Run `./gradlew --no-daemon check` on a machine with Android SDK configured.

## 12. Historical credential classification and cleanup plan

Independent redacted Gitleaks reruns found **85 matches**. The all-ref scan
identified 11 unique commits; this differs from the earlier 48-commit report,
which was not reproducible by the current redacted scan and must be reconciled
by the owner before cleanup. No secret value is recorded here.

| Finding group | Count | Classification | Revoked | Cleanup |
| --- | ---: | --- | --- | --- |
| `cmp-android/google-services.json` | 48 | Real GCP API-key/config values | Reported credentials are revoked | Required |
| `core/network/.../config/AppConfig.kt` | 12 | Real GCP API-key/config values | Reported credentials are revoked | Required |
| `secrets_demo/AuthKey.p8` | 4 | Real private key | Reported credential is revoked | Required |
| `secrets_demo/APNAuthKey.p8` | 4 | Real private key | Reported credential is revoked | Required |
| `secrets_demo/match_ci_key` | 4 | Real private key/signing material | Reported credential is revoked | Required |
| `backend-ktor/.../EnvLoaderTest.kt` | 6 | Fixture/test values; false positive | N/A | Preserve legitimate fixture, do not remove history solely for this match |
| `docs/API_REFERENCE.md` | 5 | Documentation example idempotency token; false positive | N/A | Preserve documentation fixture |
| `JwtKeyProviderImpl.kt` | 2 | PEM marker parser text; false positive | N/A | No cleanup for this match |

Safe cleanup prerequisites:

1. Owner approves revocation/rotation evidence and history rewrite.
2. Confirm origin: `https://github.com/Wolfof420Street/Leta-Pay-KMP.git`.
3. Confirm affected branches: `dev`, `codex/phase-1-security-hardening`,
   `origin/fix/production-hardening-20260521`, `origin/mvp`, and any branch
   discovered after the owner performs a fresh remote fetch.
4. Confirm tags; no tags are currently present locally.
5. Use `git filter-repo --sensitive-data-removal` or an equivalently reviewed
   repository rewrite tool. Remove credential-bearing historical blobs while
   preserving test fixtures and documentation examples.
6. Re-run Gitleaks across all cleaned refs before force-publishing.
7. Create a PR or reviewed migration procedure for the rewritten branch before
   force-push. Owner approval was received, and the rewrite was completed
   locally. No force-push has been performed because GitHub credentials are
   unavailable in this session.
8. Collaborators must discard or re-clone local clones, stash and preserve
   legitimate local changes, delete/recreate feature branches, and rebase or
   re-create any open PR branches onto the rewritten tips.
9. Rotate GitHub cached credentials/reviewer caches and invalidate stale CI
   artifacts after the rewrite.

Verified pre-cleanup backup:
`leta-pay-pre-cleanup.bundle` was created in the session state and passed
`git bundle verify`. This backup is a recovery artifact, not a publication
mechanism and must remain access-controlled because it contains the historical
findings.

## 13. VPS staging verification procedure

**Status: REQUIRES STAGING VERIFICATION.** No live VPS was accessible in this
session. Execute this checklist on a disposable staging VPS only.

1. Terminate TLS at Nginx or Caddy and pin a staging certificate.
2. Set `TRUSTED_PROXY_IPS` to the exact loopback/Docker peer address observed by
   Ktor, not to arbitrary internet ranges.
3. Configure the reverse proxy to overwrite `X-Real-IP` and
   `X-Forwarded-For` from `$remote_addr` or `{remote_host}`.
4. Verify direct loopback access:
   `curl -i http://127.0.0.1:8080/health`
5. Verify direct origin binding: from outside the VPS,
   `curl -i --connect-timeout 5 http://<public-ip>:8080/health` must fail.
6. Send a spoofed request to the public endpoint:
   `curl -H 'X-Real-IP: 1.2.3.4' -H 'X-Forwarded-For: 1.2.3.4' https://staging.example/price`
   and confirm it is bucketed by the actual TCP client IP.
7. From two independent external IPs, exhaust only the public price IP bucket
   and verify one receives `429` while the other remains allowed.
8. Enable UFW and allow only SSH, HTTP, and HTTPS; deny public binding for
   Ktor/Redis/PostgreSQL/agentkit/web/prometheus/grafana ports.
9. Confirm PostgreSQL and Redis have no published host ports and are reachable
   only on the internal Docker network.
10. Verify `/health` and container health checks; `/metrics` requires an
    authenticated session.
11. Confirm `ConfirmationWatcher` and other background workers start once and
    stop cleanly on application restart/stop.
12. Record proxy peer logs, firewall rules, package versions, health responses,
    rate-limit results, and container network inspection without secrets.

## 14. Android SDK setup

Repository values are `compileSdk=36`, `targetSdk=36`, and `minSdk=21`.
No Android build configuration should be changed to bypass a missing SDK.

Install Android SDK 36 with Android command-line tools, for example:

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  "platform-tools" "platforms;android-36" "build-tools;36.0.0"
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > local.properties
./gradlew --no-daemon :cmp-android:assembleDebug
```

Use the JDK required by the Gradle wrapper; keep `local.properties` ignored and
out of Git. A properly configured machine should verify
`:cmp-android:assembleDebug` or the repository's Android test task explicitly,
without setting a lower SDK in source.

Phase 1 remains **PARTIAL** until externally dependent credential and proxy
gates are evidenced. Do not begin Phase 2.
