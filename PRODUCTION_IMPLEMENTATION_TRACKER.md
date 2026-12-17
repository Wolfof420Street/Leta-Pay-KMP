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
| 1.1 Credential hygiene (F-01) | BLOCKED | Sensitive files are absent from the current index and match ignore rules. Redacted Gitleaks scans found 27 working-tree and 81 history matches across 28 commits. Private-key/config artifacts and environment values require owner classification; rotate confirmed live credentials and coordinate history sanitization. Templates and test/doc samples are separated as fixtures. No values were printed or rotated. |
| 1.2 Refresh rotation (F-02) | PASS | Removed the incorrect family-wide revoked-row check; sequential refresh and reuse revocation tests pass. Full suite passed on final rerun. |
| 1.3 Rate limiting (F-03–F-05) | BLOCKED for production verification | Removed shared `global:all`; added per-wallet and per-IP minute/daily AI limits plus per-IP minute/daily public-price limits. Tests prove wallet isolation, XFF resistance, IP bucket distinction, and price throttling. Actual Fly header overwrite, direct private origin access, and multi-Machine shared Redis require staging verification. |
| 1.4 Fabricated financial activity (F-07) | PASS for current code | Removed scheduled fabricated growth and positions remain `PendingStake` without chain evidence. New deterministic H2 service test verifies status/principal/rewards across repeated reads. No reconciliation method or worker remains; repeated reconciliation is not applicable until introduced. |
| 1.5 Operational endpoints (F-08) | PASS | `/metrics` requires a session; `/openapi` documents route methods, auth, responses, and disabled execution. Focused tests pass. |
| 1.6 Request size enforcement (F-10) | PASS | Streaming receive transform enforces 64 KB independent of `Content-Length`; oversized missing-length request test passes. |

Latest verification: focused yield/IP tests PASS (4 tests); full backend suite
PASS (125 tests, 13 skipped, 0 failures/errors). PostgreSQL destructive tests
(12) and the disposable Redis test (1) skipped because required opt-in test
infrastructure is unavailable. Detekt FAIL (107 weighted findings): 72 style,
13 test/assertion idiom, and 22 maintainability findings; no configured
no dedicated security rule is configured; manual review corrected BigDecimal
price validation. Spotless
FAILs across many backend Kotlin files, including generated `bin/main` content.
`:backend-ktor:build` fails at Detekt; `:backend-ktor:assemble` fails on duplicate
`common-desktop` JAR entries in `distTar`/`distZip`; Docker-targeted
`:backend-ktor:buildFatJar` passes. Phase 1 remains PARTIAL.

The production proxy and credential-owner procedures are documented in
`PHASE_1_SECURITY_HARDENING.md`. No Phase 2 work has started.

No Phase 2 work is authorized by this tracker until the Phase 1 gate passes.
