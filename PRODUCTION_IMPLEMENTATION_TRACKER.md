# Production Implementation Tracker

This tracker follows the requested six phase programme. The repository's current
authoritative backend register is `PRODUCTION_AUDIT/IMPLEMENTATION/B1/CONSOLIDATED-BACKEND-REMEDIATION-HANDOFF/02_AUTHORITATIVE_FINDINGS_REGISTER.md`;
the task mappings below retain the supplied F-IDs while recording the repository
register's corresponding CBR-IDs where they differ.

| Phase | Status | Scope / findings | Dependencies / gate |
| --- | --- | --- | --- |
| 1. Critical security and backend correctness | PARTIAL | F-01–F-05, F-07, F-08, F-10; related CBR-006, CBR-009, CBR-010, CBR-012, CBR-013C | Complete every Phase 1 acceptance criterion before Phase 2. Credential owner classification, deployed proxy verification, yield regression test, and detekt disposition remain. |
| 2. Backend reliability and operational correctness | NOT STARTED | F-09, F-11, F-12, F-13; CBR-001, CBR-002, CBR-003, CBR-007, CBR-008, CBR-013A/B, CBR-015, CBR-ENV-01..03 | Must follow Phase 1 gate. Existing project handoff recommends a separate verification foundation before parts of this phase. |
| 3. Transaction integrity and blockchain execution foundations | NOT STARTED | F-06, transaction state model, idempotency, construction, client signing, broadcast and confirmation | Must follow Phase 2 gate and preserve non-custodial signing. |
| 4. Swap, staking and DeFi functionality | NOT STARTED | Swap execution, verified staking positions and external provider reliability | Must follow Phase 3 gate. |
| 5. KMP client hardening | NOT STARTED | Authentication, network recovery, transaction recovery and platform security | Depends on backend contracts from Phases 3–4. |
| 6. Production launch readiness | NOT STARTED | Observability, performance, security, compliance and controlled rollout | All prior applicable gates plus independent security and operational verification. |

## Phase 1 task status

| Task | Status | Evidence / remaining work |
| --- | --- | --- |
| 1.1 Credential hygiene (F-01) | PARTIAL | Ignore rules added and credential-like tracked artifacts removed from the Git index while preserving working copies. Values were not printed. Several files have real credential formats or non-placeholder-looking values. Rotate after owner verification; history sanitization is required if any value was live. |
| 1.2 Refresh rotation (F-02) | PASS | Removed the incorrect family-wide revoked-row check; sequential refresh and reuse revocation tests pass. Full suite passed on final rerun. |
| 1.3 Rate limiting (F-03–F-05) | PARTIAL | Removed shared `global:all`; added per-wallet and per-IP minute/daily AI limits plus per-IP minute/daily public-price limits. Fly `Fly-Client-IP` is used for IP buckets; route tests pass, deployed proxy topology remains to verify. |
| 1.4 Fabricated financial activity (F-07) | PARTIAL | Removed periodic fabricated growth reconciliation; a newly requested position is `PendingStake` rather than `Active` until chain evidence exists. No dedicated service-level evidence test added. |
| 1.5 Operational endpoints (F-08) | PASS | `/metrics` requires a session; `/openapi` documents route methods, auth, responses, and disabled execution. Focused tests pass. |
| 1.6 Request size enforcement (F-10) | PASS | Streaming receive transform enforces 64 KB independent of `Content-Length`; oversized missing-length request test passes. |

Latest verification: focused hardening tests PASS (26 tests); final full offline
backend suite PASS (122 tests, 13 skipped, 0 failures/errors). Detekt FAIL (106
weighted findings, no suppressions). The Phase 1 gate remains closed while
criteria are PARTIAL/FAIL.

No Phase 2 work is authorized by this tracker until the Phase 1 gate passes.
