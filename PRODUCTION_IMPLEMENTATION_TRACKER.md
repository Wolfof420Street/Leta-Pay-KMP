# Production Implementation Tracker

This tracker follows the requested six phase programme. The repository's current
authoritative backend register is `PRODUCTION_AUDIT/IMPLEMENTATION/B1/CONSOLIDATED-BACKEND-REMEDIATION-HANDOFF/02_AUTHORITATIVE_FINDINGS_REGISTER.md`;
the task mappings below retain the supplied F-IDs while recording the repository
register's corresponding CBR-IDs where they differ.

| Phase | Status | Scope / findings | Dependencies / gate |
| --- | --- | --- | --- |
| 1. Critical security and backend correctness | PARTIAL | F-01–F-05, F-07, F-08, F-10; related CBR-006, CBR-009, CBR-010, CBR-012, CBR-013C | Complete every Phase 1 acceptance criterion before Phase 2. Credential owner classification/rotation, production proxy verification, PostgreSQL/Redis integration tests, Spotless cleanup, and remaining maintainability findings remain. |
| 2. Backend reliability and operational correctness | NOT STARTED | F-09, F-11, F-12, F-13; CBR-001, CBR-002, CBR-003, CBR-007, CBR-008, CBR-013A/B, CBR-015, CBR-ENV-01..03 | Must follow Phase 1 gate. Existing project handoff recommends a separate verification foundation before parts of this phase. |
| 3. Transaction integrity and blockchain execution foundations | NOT STARTED | F-06, transaction state model, idempotency, construction, client signing, broadcast and confirmation | Must follow Phase 2 gate and preserve non-custodial signing. |
| 4. Swap, staking and DeFi functionality | NOT STARTED | Swap execution, verified staking positions and external provider reliability | Must follow Phase 3 gate. |
| 5. KMP client hardening | NOT STARTED | Authentication, network recovery, transaction recovery and platform security | Depends on backend contracts from Phases 3–4. |
| 6. Production launch readiness | NOT STARTED | Observability, performance, security, compliance and controlled rollout | All prior applicable gates plus independent security and operational verification. |

## Phase 1 task status

| Task | Status | Evidence / remaining work |
| --- | --- | --- |
| 1.1 Credential hygiene (F-01) | PARTIAL (history pending) | Revoked local key/service-account files removed from working tree and ignored by `.gitignore`. Redacted Gitleaks working-tree scan has 5 fixture-only matches (`EnvLoaderTest.kt`, `docs/API_REFERENCE.md`). Git history still has 85 matches across 48 commits; history rewrite requires explicit owner approval. |
| 1.2 Refresh rotation (F-02) | BLOCKED (suite instability) | Removed the incorrect family-wide revoked-row check; the refresh reuse test passed in isolation, but the fresh full rerun failed once and requires repeatable suite pass evidence. |
| 1.3 Rate limiting (F-03–F-05) | BLOCKED for VPS verification | Removed shared `global:all`; added per-wallet and per-IP minute/daily AI limits plus per-IP minute/daily public-price limits. `RateLimitPlugin` trusts `X-Real-IP` only from `TRUSTED_PROXY_IPS` (`InetAddress`), with strict IPv4/IPv6 literal validation. Live VPS Nginx/Caddy proxy verification remains externally blocked. |
| 1.4 Fabricated financial activity (F-07) | PASS for current code | Removed scheduled fabricated growth and positions remain `PendingStake` without chain evidence. New deterministic H2 service test verifies status/principal/rewards across repeated reads. No reconciliation method or worker remains; repeated reconciliation is not applicable until introduced. |
| 1.5 Operational endpoints (F-08) | PASS | `/metrics` requires a session; `/openapi` documents route methods, auth, responses, and disabled execution. Focused tests pass. |
| 1.6 Request size enforcement (F-10) | PASS | Streaming receive transform enforces 64 KB independent of `Content-Length`; oversized missing-length request test passes. |

## External verification closure status

| Gate | Status | Evidence |
| --- | --- | --- |
| Repository/HEAD/working tree at implementation handoff | VERIFIED | Branch `codex/phase-1-security-hardening`; HEAD `ccbe49fabd5a14fe1049c6fd4698d3eabbd596ef`; all five listed commits are ancestors; worktree was clean before report edits. |
| Backend static/build gates | VERIFIED | Detekt **0 findings**, Spotless PASS, assemble PASS, fat JAR PASS. |
| Full backend suite stability | BLOCKED | Fresh rerun: 132 tests, 117 passed, 13 skipped, 2 failed. Both failed tests passed isolated reruns; a clean repeatable full rerun is required. |
| PostgreSQL 16 integration | VERIFIED | Disposable PostgreSQL 16: 14/14 migration tests passed, 0 skipped/failures; container and database removed. |
| Redis integration | VERIFIED | Disposable Redis 7: 1/1 guarded integration test passed with integration opt-in; container removed. |
| Git history credential cleanup | REQUIRES OWNER APPROVAL | Owner approved. The backup was created, credential-bearing paths were removed locally, and the post-cleanup rescan retained only 13 test/documentation/parser-marker matches. Force-push is pending because GitHub credentials are unavailable in this session. |
| VPS staging verification | REQUIRES STAGING VERIFICATION | TLS/proxy/header/firewall/network/health/worker checklist remains to be executed on an accessible staging VPS. |
| Android build | BLOCKED | SDK 36 is installed at `/home/wolf/Android/Sdk`; dependency repositories were reachable. `:cmp-android:assembleDebug` reaches Google Services configuration but fails because the revoked `cmp-android/google-services.json` is intentionally absent. |

Latest external evidence:

- PostgreSQL 16: **14 passed** in a disposable database/container.
- Redis 7: **1 passed** with `REDIS_TEST_ALLOW_INTEGRATION=true`.
- Detekt: **PASS**, 0 findings.
- Spotless, assemble, and fat JAR: **PASS**.
- A fresh full suite rerun: **117 passed, 13 skipped, 2 failed**. Both failures
  passed isolated reruns, so suite instability is not yet closed.
- Android SDK: not configured on this machine.

Phase 1 remains **PARTIAL**.

The production proxy and credential-owner procedures are documented in
`PHASE_1_SECURITY_HARDENING.md`. No Phase 2 work has started.

No Phase 2 work is authorized by this tracker until the Phase 1 gate passes.
