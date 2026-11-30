# Phase 2B-2 implementation status

**Status: PARTIAL; Draft review only. Not ready to merge.** This implementation began only after PR #5 was merged and the resulting `main` SHA, tree and Required CI were verified. It is limited to synthetic market events and virtual JPY ledger data.

## P-R1 — PARTIAL, code implemented; target-head Formal pending

- Account creation is create-only at expected revision `null`, starts at revision 1, and constructor failure raises `LedgerAccountCreationException`; it cannot silently return an in-memory-only new account.
- Existing-account updates carry the expected revision, increment it monotonically, verify it inside the Room transaction, and use a SQL compare-and-swap update. This protects even when independent Room instances hold stale snapshots. A stale writer is rejected without applying its candidate state; the in-memory ledger halts at its last revision.
- Commit results distinguish committed, not committed, revision conflict, and unknown outcome. After a transaction exception, the adapter probes durable revision/snapshot to distinguish committed-with-lost-response from uncommitted failure where the DB remains readable. Probe failure yields `OutcomeUnknown` and requires reload/audit.
- `loadResult()` distinguishes `NotFound`, `Corrupt`, and `Unavailable`; restore remains feed-stopped and does not reuse old prices. New schema-v1 revision column is in this unmerged Draft schema; it is not a migration of a released database. No destructive migration fallback exists.
- Account creation also rejects orphan journal rows when the checkpoint is missing, preventing corrupt account data from being silently initialized as a new account.
- Added Android instrumentation for stale writers across two Room instances, duplicate account creation, preserved halted state, missing-versus-corrupt account classification, and rejecting creation over an orphan journal. It compiled locally; target-head Formal execution is pending.

P-R1 remains PARTIAL until API 26/36 execute the new Room concurrency/corruption instrumentation and the response-loss resolution path has a direct fault-injection test. JVM tests verify failed commit fail-closed behavior but are not SQLite transaction-boundary proof.

## P-R2 — NOT STARTED

The synthetic input event rows and ledger entry rows remain separate journals. There is no common sequence from account creation through full virtual command records, no persisted complete account configuration, and no single ordered replay input stream.

## P-R3 — NOT STARTED

Restore audits ledger entries and checks saved input fingerprints, but still loads the checkpoint projection. It does not rebuild all balances, sessions, order state and idempotency from a unified command/event stream.

## P-R4 — NOT STARTED

There is no SQLite failure injection at transaction boundaries A–E, no rollback/retry proof for partial close or cancellation, and no proof of exactly-once resolution after process death.

## P-R5 — PARTIAL

The existing instrumentation proves Room close/reopen and rejection of new orders before fresh data. It does not terminate the target process, record differing PIDs, verify real process relaunch, or test a second termination during recovery.

## P-R6 — PARTIAL

The exported Room schema now contains the revision column and load detects schema/policy mismatch and row/checkpoint inconsistency. Disk-full, actual read-only/write-denied, corrupt-database, missing-journal/checkpoint, policy mismatch, and migration-forward tests are not implemented.

## Local Cloud evidence

On this source tree, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 90 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests: `NO-SOURCE`; persistence Instrumentation compiled but was not run locally. Lint reported 0 errors and one `MissingApplicationIcon` warning. Debug APK: 11,761,460 bytes; SHA-256 `699208b27dcf4a67d1d2bdc3f4bbb37ad8ed5327299331728e0ee946d44d1fa6`.

## Remaining acceptance gaps

- P-R1 target-head CI/Formal and cross-instance Room instrumentation are pending at this writing.
- Do not treat this branch as `MARKETLAB_PHASE_2B2_COMPLETE`. P-R2 through P-R6 remain incomplete, and P-R1 has the explicit fault-injection gap above.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.
