# Phase 2B-2 implementation status

**Status: PARTIAL; Draft review only. Not ready to merge.** This implementation began only after PR #5 was merged and the resulting `main` SHA, tree and Required CI were verified. It is limited to synthetic market events and virtual JPY ledger data.

## P-R1 — PARTIAL, code implemented; target-head Formal pending

- Account creation is create-only at expected revision `null`, starts at revision 1, and constructor failure raises `LedgerAccountCreationException`; it cannot silently return an in-memory-only new account.
- Existing-account updates carry the expected revision, increment it monotonically, verify it inside the Room transaction, and use a SQL compare-and-swap update. This protects even when independent Room instances hold stale snapshots. A stale writer is rejected without applying its candidate state; the in-memory ledger halts at its last revision. Before appending, the adapter verifies immutable account configuration plus the durable financial/input journal rows against the old checkpoint.
- Commit results distinguish committed, not committed, revision conflict, and unknown outcome. After a transaction exception, the adapter probes durable revision/snapshot to distinguish committed-with-lost-response from uncommitted failure where the DB remains readable. Probe failure yields `OutcomeUnknown` and requires reload/audit.
- `loadResult()` distinguishes `NotFound`, `Corrupt`, and `Unavailable`; restore remains feed-stopped and does not reuse old prices. New schema-v1 revision column is in this unmerged Draft schema; it is not a migration of a released database. No destructive migration fallback exists.
- Account creation also rejects orphan journal rows when the checkpoint is missing, preventing corrupt account data from being silently initialized as a new account.
- Added Android instrumentation for stale writers across two Room instances, duplicate account creation, revision preservation, missing-versus-corrupt account classification, and rejecting creation over an orphan journal. It compiled locally; target-head Formal execution is pending.

P-R1 remains PARTIAL until API 26/36 execute the new Room concurrency/corruption instrumentation and the response-loss resolution path has a direct fault-injection test. JVM tests verify failed commit fail-closed behavior but are not SQLite transaction-boundary proof.

## P-R2 — IMPLEMENTED; local JVM coverage PASS, Android execution pending

- Added `ledger_input_journal`, a single per-account sequence beginning with immutable `AccountCreated` configuration and followed by committed synthetic market events, order submissions, cancellations, virtual-time changes, recovery transitions, and integrity halts. Each record carries its full typed input, context clocks/cursor/session/generation, deterministic result, policy/log versions, and committed marker.
- Order rejections, duplicate market inputs, and idempotent resends do not append state-changing records. A failed or ambiguous commit does not advance the in-memory projection.
- Account configuration persists the initial JPY balance, instrument/pair/price increment/settlement currency, freshness policy, financial rule version, ledger policy version, and input format version. Restore checks any supplied compatibility settings against this immutable record.
- Room commits the common input suffix, financial journal suffix, and checkpoint revision in one transaction. Update checks now compare existing durable journal rows against the old checkpoint before appending.

## P-R3 — IMPLEMENTED; local JVM coverage PASS, Android execution pending

- `VirtualLedger.replay(snapshot)` creates a fresh ledger from the first `AccountCreated` record and replays every later committed input in its saved order. It does not use the saved projection as replay input.
- Replay compares each derived result and record, then compares the rebuilt balances, realized P/L, lots, orders/transitions, fills, FIFO allocations, settlements, virtual time, feed/session/generation/cursor, idempotency state, halt state, and revision to the saved checkpoint. The independent `LedgerAuditor` runs against the rebuilt result.
- Replay rejects sequence gaps/reordering, duplicate IDs, altered payload/context/result, unsupported policies, and changed checkpoint data. Recovery-start, recovery-cancel, and recovery-complete records are included.
- JVM tests exercise common sequencing, same-context idempotency, rejection exclusion, full replay, recovery replay, altered sequence/input/checkpoint rejection.

## P-R4 — IN PROGRESS

Added a test-only Room fault-injection seam at transaction boundaries A–E: before transaction; after input rows; after financial rows; after checkpoint update before transaction commit; and after commit before response. Android instrumentation covers a real SQLite input append at each boundary: A–D assert rollback and unchanged durable snapshot; E resolves the committed checkpoint after a lost response and verifies duplicate event replay does not append twice. The instrumentation compiles but has not run on a device. Broader order, partial-close, cancellation, and recovery-cancellation fault coverage remains pending.

## P-R5 — IMPLEMENTED; Formal device execution pending

Added host-driven instrumentation stages that create a synthetic portfolio, force-stop the target app, and restore it in a new process with PID comparison. The fixture includes multiple fills, a partial close and settlement, open positions, waiting limit/stop orders, cancellation, and expiry. Restore checks balances, positions, histories, independent replay, audit, no stale quote reuse, and a fresh synthetic-session fill. A second scenario blocks immediately after the durable `RecoveryStarted` commit; the host terminates that process and a fresh process resumes recovery, cancels old pending orders, and replays/audits the result. `verify-android-formal.sh` orchestrates these stages and records diagnostics. The host orchestration and instrumentation compile/shell-parse locally, but API 26/36 execution is pending because this Cloud task has no connected emulator.

## P-R6 — PARTIAL

The exported Room schema contains the commit and common-input sequence fields. Loading checks schema/policy versions, journal/checkpoint alignment, input row identity/content, and immutable account configuration. Instrumentation now deletes a persisted input row and verifies corruption is detected and a writer cannot append over the gap. Actual SQLite capacity exhaustion, read-only/write-denied storage, database-file corruption, unsupported policy/schema, and forward-migration tests remain pending.

## Local Cloud evidence

On the current source tree, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 92 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests: `NO-SOURCE`; Android persistence/process Instrumentation compiled but was not run locally. Lint reported 0 errors and one `MissingApplicationIcon` warning. Debug APK: 11,794,228 bytes; SHA-256 `5e5accf68eb8770c4b5be2d3320c495cb2608eaef18b3b8823432f5fd35ae065`. `bash -n scripts/verify-android-formal.sh` and `git diff --check` pass. No emulator is attached to this Cloud task, so no target-head Instrumentation, Required CI, or Formal result is claimed here.


## Remaining acceptance gaps

- P-R1 cross-instance Room instrumentation and commit-response fault injection remain to be rerun against the candidate head.
- P-R4/P-R5 Android instrumentation, process PID transitions, and recovery interruption remain unobserved until GitHub Formal runs on API 26 and API 36.
- Do not treat this branch as `MARKETLAB_PHASE_2B2_COMPLETE`. P-R2 through P-R6 remain incomplete, and P-R1 has the explicit fault-injection gap above.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.
