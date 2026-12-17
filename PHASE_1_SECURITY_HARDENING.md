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
credential-owner actions, a yield regression test, proxy deployment verification,
and disposition of existing static-analysis findings.

## 2. Audit findings addressed

- **F-01 (PARTIAL):** Added ignore rules and removed credential-like local files
  from the Git index without deleting the local working copies.
- **F-02 (PASS):** Normal sequential refreshes no
  longer fail merely because a prior token in the family was revoked. The
  compare-and-set still detects a reused or concurrently consumed token and
  revokes the family.
- **F-03 (PASS):** Removed the shared
  `global:all` limiter bucket.
- **F-04 (PARTIAL):** Rate-limit keys use Fly's edge-provided `Fly-Client-IP`;
  `X-Forwarded-For` remains ignored. Deployed proxy topology needs verification.
- **F-05 (PASS):** AI calls have per-wallet and
  per-IP minute and daily budgets on parsing, planning, and both streaming
  routes. Public prices now have per-IP minute and daily budgets.
- **F-07 (PARTIAL):** Removed the scheduled 0.05% compounded position growth and
  stopped creating new staking positions as `Active` before chain evidence.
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

## 7. Tests executed and build results

- Baseline: `./gradlew --offline --no-daemon :backend-ktor:test` — **PASS**
  (BUILD SUCCESSFUL; 146 actionable tasks).
- Post-change focused run: `./gradlew --offline --no-daemon :backend-ktor:test
  --tests 'com.letapay.backend.service.RefreshTokenHardeningTest' --tests
  'com.letapay.backend.ApplicationTest'` — **PASS** (BUILD SUCCESSFUL; 146
  actionable tasks).
- Previous full backend suite: `./gradlew --offline --no-daemon :backend-ktor:test` —
  **PASS** on final rerun (119 tests, 13 skipped, 0 failures, 0 errors). One
  earlier run had an order-sensitive failure in
  `AuthRoutesTest.reuse of rotated refresh token revokes the active token
  family` at its initial signature-verification response; that test passed in
  isolation and the complete suite passed on rerun. The transient failure was
  not suppressed.
- Static analysis: `./gradlew --no-daemon :backend-ktor:detekt` — **FAIL**
  (106 weighted issues across the backend, including existing findings in
  `MigrationRunner`, `DependencyInjection`, `CoinbaseService`, auth tests, and
  other files). The changed regression test was shortened after the first
  analysis and the rerun reported 106 weighted issues. No findings were
  suppressed.
- Latest focused run for `Phase7Test`, `ApplicationTest`, `PriceRoutesTest`,
  and `RefreshTokenHardeningTest` — **PASS** (26 tests; 0 failures/errors).
- Final full backend suite: `./gradlew --offline --no-daemon :backend-ktor:test`
  — **PASS** (BUILD SUCCESSFUL; 122 tests, 13 skipped, 0 failures, 0 errors).
- One overlapping run observed a compile failure because it compiled while
  edits were in flight and included a temporarily removed helper. The helper
  was restored before the clean focused rerun.

## 8. Security implications

Several tracked environment and key files have non-placeholder-looking values
or valid credential formats. They must be treated as potentially exposed until
the credential owner verifies them. No values were printed. The affected paths
appear in reachable Git history (four to six commits per path in the inspected
repository). Rotate confirmed live secrets and signing keys, then arrange
history sanitization and coordinate the rewritten history with all clones. No
credentials were rotated and no history was rewritten.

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
- Fly forwarded-header trust relies on the documented edge header; deployed
  proxy topology and origin reachability still need operational verification.
- No dedicated service-level yield regression test proves pending positions do
  not accrue rewards; source review confirms reconciliation and growth were removed.
- Confirmed live credentials require owner action; no automatic rotation or
  shared-history rewrite was performed.
- Staking still lacks receipt reconciliation; pending positions are not proof
  of successful staking.
- No commit was created.

## 10. Acceptance criteria status

| Criterion | Status |
| --- | --- |
| Secret-like files are appropriately handled | PARTIAL |
| Refresh rotation supports multiple sequential requests | PASS (focused regression test) |
| Genuine token reuse is detected | PASS (focused regression test) |
| Rate limits are isolated between users | PASS (AI wallet-isolation route test) |
| AI and public price endpoints have abuse protection | PASS (abuse/isolation and price budget tests) |
| No artificial staking growth remains | PARTIAL (source corrected; test evidence pending) |
| Sensitive operational endpoints are protected | PASS (`/metrics` authentication and OpenAPI tests) |
| Request-size limits cannot be bypassed through chunked transfer | PASS (oversized body without declared length rejected) |
| Relevant automated tests pass | PASS (final full suite: 122 tests, 13 skipped, 0 failures/errors); detekt reports 106 weighted findings |

## 11. Recommended next steps

Add a service-level yield regression test, verify deployed proxy topology,
classify/rotate any live credentials with the owner, and disposition detekt
findings before considering the Phase 1 gate.
