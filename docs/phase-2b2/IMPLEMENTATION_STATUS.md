# Phase 2B-2 implementation status

**Status: PARTIAL; Draft review only. Not ready to merge.** This implementation began only after PR #5 was merged and the resulting `main` SHA, tree and Required CI were verified. It is limited to synthetic market events and virtual JPY ledger data.

## P-R1 — IMPLEMENTED; API 26/36 Room instrumentation PASS

- Account creation is create-only at expected revision `null`, starts at revision 1, and constructor failure raises `LedgerAccountCreationException`; it cannot silently return an in-memory-only new account.
- Existing-account updates carry the expected revision, increment it monotonically, verify it inside the Room transaction, and use a SQL compare-and-swap update. This protects even when independent Room instances hold stale snapshots. A stale writer is rejected without applying its candidate state; the in-memory ledger halts at its last revision. Before appending, the adapter verifies immutable account configuration plus the durable financial/input journal rows against the old checkpoint.
- Commit results distinguish committed, not committed, revision conflict, and unknown outcome. After a transaction exception, the adapter probes durable revision/snapshot to distinguish committed-with-lost-response from uncommitted failure where the DB remains readable. Probe failure yields `OutcomeUnknown` and requires reload/audit.
- `loadResult()` distinguishes `NotFound`, `Corrupt`, and `Unavailable`; restore remains feed-stopped and does not reuse old prices. New schema-v1 revision column is in this unmerged Draft schema; it is not a migration of a released database. No destructive migration fallback exists.
- Account creation also rejects orphan journal rows when the checkpoint is missing, preventing corrupt account data from being silently initialized as a new account.
- Android instrumentation on API 26/36 passed for stale writers across two Room instances, duplicate account creation, revision preservation, missing-versus-corrupt account classification, and rejecting creation over an orphan journal.

The response-loss resolution path has an SQLite transaction fault-injection test described under P-R4. It passed on API 26/36.

## P-R2 — IMPLEMENTED; JVM and API 26/36 instrumentation PASS

- Added `ledger_input_journal`, a single per-account sequence beginning with immutable `AccountCreated` configuration and followed by committed synthetic market events, order submissions, cancellations, virtual-time changes, recovery transitions, and integrity halts. Each record carries its full typed input, context clocks/cursor/session/generation, deterministic result, policy/log versions, and committed marker.
- Order rejections, duplicate market inputs, and idempotent resends do not append state-changing records. A failed or ambiguous commit does not advance the in-memory projection.
- Account configuration persists the initial JPY balance, instrument/pair/price increment/settlement currency, freshness policy, financial rule version, ledger policy version, and input format version. Restore checks any supplied compatibility settings against this immutable record.
- Room commits the common input suffix, financial journal suffix, and checkpoint revision in one transaction. Update checks now compare existing durable journal rows against the old checkpoint before appending.

## P-R3 — IMPLEMENTED; deterministic replay and independent audit PASS

- `VirtualLedger.replay(snapshot)` creates a fresh ledger from the first `AccountCreated` record and replays every later committed input in its saved order. It does not use the saved projection as replay input.
- Replay compares each derived result and record, then compares the rebuilt balances, realized P/L, lots, orders/transitions, fills, FIFO allocations, settlements, virtual time, feed/session/generation/cursor, idempotency state, halt state, and revision to the saved checkpoint. The independent `LedgerAuditor` runs against the rebuilt result.
- Replay rejects sequence gaps/reordering, duplicate IDs, altered payload/context/result, unsupported policies, and changed checkpoint data. Recovery-start, recovery-cancel, and recovery-complete records are included.
- JVM tests exercise common sequencing, same-context idempotency, rejection exclusion, full replay, recovery replay, altered sequence/input/checkpoint rejection.

## P-R4 — PARTIAL; SQLite transaction-boundary cases A–E PASS

Added a test-only Room fault-injection seam at transaction boundaries A–E: before transaction; after input rows; after financial rows; after checkpoint update before transaction commit; and after commit before response. Android instrumentation covers a real SQLite input append at each boundary: A–D assert rollback and unchanged durable snapshot; E resolves the committed checkpoint after a lost response and verifies duplicate event replay does not append twice. These cases passed on API 26/36. Broader order, partial-close, cancellation, and recovery-cancellation fault coverage remains pending.

## P-R5 — PARTIAL; first process restart PASS, interrupted recovery pending

Added host-driven instrumentation stages that create a synthetic portfolio, force-stop the target app, and restore it in a new process with PID comparison. The fixture includes multiple fills, a partial close and settlement, open positions, waiting limit/stop orders, cancellation, and expiry. Restore checks balances, positions, histories, independent replay, audit, no stale quote reuse, and a fresh synthetic-session fill. This first process replacement stage passed on API 26/36. A second scenario attempts to terminate the process immediately after the durable `RecoveryStarted` commit. In the first Formal run, the target Instrumentation process crashed before the host observed the commit marker and ADB reported the emulator offline. The test now explicitly kills its own target PID at the post-commit/pre-memory-update boundary, avoiding an indefinite blocking wait; rerun is pending. Until the second process restart and recovery audit pass, P-R5 remains PARTIAL.

## P-R6 — PARTIAL

The exported Room schema contains the commit and common-input sequence fields. Loading checks schema/policy versions, journal/checkpoint alignment, input row identity/content, and immutable account configuration. Instrumentation now deletes a persisted input row and verifies corruption is detected and a writer cannot append over the gap. Actual SQLite capacity exhaustion, read-only/write-denied storage, database-file corruption, unsupported policy/schema, and forward-migration tests remain pending.

## Local Cloud evidence (before the latest Instrumentation-only adjustment)

At HEAD `6e1b19d26d36b48eb9240fa63cdd076c7b4eab17`, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 93 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests: `NO-SOURCE`. Lint reported 0 errors and one `MissingApplicationIcon` warning. Debug APK: 11,794,228 bytes; SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. Latest-head Required CI run 46384815796 passed 4/4 after retrying the transient KSP plugin-resolution failure in its unit job. Formal run 46384815627 failed in the second process-interruption stage on API 26/36; standard connected tests reported 12 cases, 0 failures/errors, 5 skipped (the 5 host-gated process test methods) on both APIs. The first host-driven prepare/restart flow passed; the second interruption/restart flow did not complete. Artifacts: API 26 `15360327343`, API 36 `15361245405`. Formal preflight confirmed readable/writable `/dev/kvm` and usable KVM acceleration on both hosted runners. The current Instrumentation-only fix has compiled locally and awaits a fresh Formal run.


## Remaining acceptance gaps

- P-R5 second process death, recovery resume, and post-recovery audit remain unverified after the newly changed test-only kill mechanism.
- P-R6 disk-full, actual read-only/write denial, broad database corruption, unsupported policy/schema, and forward-migration tests remain pending.
- Do not treat this branch as `MARKETLAB_PHASE_2B2_COMPLETE`. P-R1/P-R2/P-R3 are implemented and their reported checks passed; P-R4 is partial, P-R5 is partial, and P-R6 is partial.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.
