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
- **F-04 (BLOCKED for production verification):** Rate-limit keys use Fly's
  edge-provided `Fly-Client-IP`; `X-Forwarded-For` remains ignored. Local tests
  verify spoofed XFF cannot rotate a bucket and that distinct Fly IP values
  produce distinct buckets. These tests cannot prove Fly overwrites the header
  or that the origin is inaccessible directly; staging verification is required.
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

- Baseline: `./gradlew --offline --no-daemon :backend-ktor:test` — **PASS**
  (BUILD SUCCESSFUL; 146 actionable tasks).
- Post-change focused run: `./gradlew --offline --no-daemon :backend-ktor:test
  --tests 'com.letapay.backend.service.RefreshTokenHardeningTest' --tests
  'com.letapay.backend.ApplicationTest'` — **PASS** (BUILD SUCCESSFUL; 146
  actionable tasks).
- Focused hardening tests: `./gradlew --offline --no-daemon :backend-ktor:test
  --tests 'com.letapay.backend.service.YieldServiceHardeningTest' --tests
  'com.letapay.backend.PriceRoutesTest'` — **PASS** (4 tests).
- Final full backend suite: `./gradlew --offline --no-daemon :backend-ktor:test`
  — **PASS** (125 tests, 13 skipped, 0 failures/errors).
- Detekt: `./gradlew --offline --no-daemon :backend-ktor:detekt` — **FAIL**
  (107 weighted issues / 107 findings in XML). Categories: 72 line-length style
  findings; 13 `UseCheckOrError` findings (mostly defensive test assertions);
  22 maintainability findings covering complexity, nesting, method/class size,
  return/throw counts, and one complex condition. Detekt has no dedicated
  security rules enabled, so its output is not evidence that the code has no
  security defects. Manual review found a floating-point price validation and
  replaced it with `BigDecimal`; the `InstanceOfCheckForException` finding was
  removed with a redundant timeout check, and an unused schema property was
  removed. Remaining findings are style/maintainability or test idiom issues;
  no unsafe behavior was identified in them. Broad decomposition/formatting is
  deferred to avoid unrelated rewrites. Detekt is not green.
- Formatting: `./gradlew --offline --no-daemon :backend-ktor:spotlessCheck` —
  **FAIL** across many backend Kotlin files, including generated `bin/main`
  content and source files. The global formatter was not applied because it
  would rewrite dozens of files outside this batch.
- Build: `./gradlew --offline --no-daemon :backend-ktor:build` — **FAIL** at
  Detekt. `:backend-ktor:assemble` also **FAILS** because `distTar`/`distZip`
  see duplicate `common-desktop` JAR entries. Docker-targeted
  `:backend-ktor:buildFatJar` — **PASS** (BUILD SUCCESSFUL).
- PostgreSQL integration: 12 destructive PostgreSQL 16 tests were skipped
  because `PG_TEST_ALLOW_DESTRUCTIVE=true`, `PG_TEST_URL`, and a disposable
  `PG_TEST_CREATED_DB` were not provided. The test suite intentionally refuses
  to run without that guarded environment. One Redis integration test was
  skipped because its explicit disposable Redis URL was not configured. Local
  H2-backed unit/integration tests did execute.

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
- Redacted Gitleaks scans reported 27 working-tree matches (including duplicate
  generated files and the ignored local key files) and 81 history matches across
  28 commits. History matches include Firebase/GCP key candidates, the APNs and
  Apple key files, the CI private key, source/test examples, and documentation
  samples. These are scanner detections, not proof that each value remains
  active. Given the repository's GitHub location, treat potentially live
  credentials in history as exposed to repository readers until confirmed.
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
| Secret-like files are appropriately handled | BLOCKED (owner must classify and rotate potentially live values; history cleanup follows) |
| Refresh rotation supports multiple sequential requests | PASS (focused regression test) |
| Genuine token reuse is detected | PASS (focused regression test) |
| Rate limits are isolated between users | PASS (AI wallet-isolation route test) |
| AI and public price endpoints have abuse protection | PASS (abuse, wallet isolation, XFF resistance, IP bucket isolation, and price budget tests) |
| No artificial staking growth remains | PASS for current code; no reconciliation worker/method exists |
| Sensitive operational endpoints are protected | PASS (`/metrics` authentication and OpenAPI tests) |
| Request-size limits cannot be bypassed through chunked transfer | PASS (oversized body without declared length rejected) |
| Relevant automated tests pass | PARTIAL (125 pass, 13 skipped, 0 failures/errors; PostgreSQL and Redis integration gates remain environment-dependent) |
| Production proxy behavior verified | BLOCKED (staging/infrastructure access required) |
| Security/correctness static-analysis findings resolved | PASS for reviewed Detekt findings (no security rules configured); financial amount validation was corrected; remaining findings are documented style/maintainability/test idiom |
| No critical Phase 1 issues remain | BLOCKED (credential owner and production proxy gates remain) |

## 11. Required external gates

1. Credential owner classifies each item above, checks provider activity and
   access logs, rotates/revokes every confirmed live value, updates deployment
   secret stores, and coordinates history sanitization. No history rewrite is
   authorized or performed by this work.
2. Deploy the branch to isolated Fly staging with at least two app Machines and
   shared Redis. From two independent external client IPs, exercise the public
   price limit; one IP must hit 429 while the other remains allowed. Repeat with
   changing `X-Forwarded-For` and `Fly-Client-IP` headers from one source; the
   observed bucket must continue to follow that source's real IP. Repeat across
   both Machines to verify shared buckets.
3. From an authorized test Machine in the same Fly organization, attempt a
   direct connection to the app's private address while forging
   `Fly-Client-IP`. Confirm the application cannot be reached directly, or
   restrict private networking to an approved subnet/proxy before rollout.
   [Fly support guidance](https://community.fly.io/t/security-guidance-verifying-fly-proxy-socket-peers-and-forwarded-headers/28891)
   says the edge overwrites `Fly-Client-IP` for HTTP service requests, but
   private Machine networking can bypass the proxy.
4. Run the guarded PostgreSQL 16 migration suite against a newly created,
   disposable database with `PG_TEST_ALLOW_DESTRUCTIVE=true` and matching
   `PG_TEST_URL`/`PG_TEST_CREATED_DB`; run the disposable Redis test with its
   documented integration URL.
5. Correct Spotless target exclusions for generated `bin` output and schedule
   the remaining source formatting cleanup. Review/fix the remaining Detekt
   maintainability findings in a separate scoped batch.

Phase 1 remains **PARTIAL** until externally dependent credential and proxy
gates are evidenced. Do not begin Phase 2.
