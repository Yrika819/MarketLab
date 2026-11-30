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
- JVM tests exercise common sequencing, same-context idempotency, rejection exclusion, full replay, recovery replay, and rejection of missing/duplicate/reordered input, changed clocks, Quote contents, command payload/result, initial settings, financial history, and checkpoint data.

## P-R4 — PARTIAL; SQLite transaction-boundary cases A–E PASS

Added a test-only Room fault-injection seam at transaction boundaries A–E: before transaction; after input rows; after financial rows; after checkpoint update before transaction commit; and after commit before response. Android instrumentation covers a real SQLite input append at each boundary: A–D assert rollback and unchanged durable snapshot; E resolves the committed checkpoint after a lost response and verifies duplicate event replay does not append twice. These cases passed on API 26/36. Broader order, partial-close, cancellation, and recovery-cancellation fault coverage remains pending.

## P-R5 — PARTIAL; first process restart PASS, interrupted recovery pending

Host-driven instrumentation creates a synthetic portfolio, force-stops the target app, and restores it in a new process with PID and `/proc` start identity comparison. The fixture includes multiple fills, a partial close and settlement, open positions, waiting limit/stop orders, cancellation, and expiry. Restore checks balances, positions, histories, independent replay, audit, no stale quote reuse, and a fresh synthetic-session fill. The earlier normal process-replacement stage passed on API 26/36. The second scenario now independently reopens SQLite after `RecoveryStarted` commits, writes a run-scoped evidence marker, waits at the pre-memory-publication boundary, and lets the host verify the process is alive before explicitly force-stopping it. Host evidence records the PID disappearance; the next instrumentation stage verifies the second process and resumes recovery. Fresh API 26/36 execution is pending, so P-R5 remains PARTIAL.

## Formal remediation changes in the current worktree

- Removed the `rg` dependency and stopped relying on `adb logcat -c`; recovery evidence is keyed by a unique GitHub run/attempt/API/run ID and checked against the PR head SHA.
- Added bounded ADB readiness checks for the selected serial, boot state/identity, Android API, installed package, and instrumentation runner. A changed emulator boot identity invalidates prior in-run evidence.
- Added explicit classifications for absent markers, marker-command failures/timeouts, ADB communication failure, emulator offline, and invalid/stale markers. Interruption cleanup is bounded and preserves the original failure.
- Connected XML now requires all seven normal app/persistence tests to execute and exactly the five host-only process stages to be reported as skipped. Host stages are separately required and recorded as JSON.
- Local Cloud verification after the changes: `clean :app:assembleDebug :core:test :app:lintDebug :app:compileDebugAndroidTestKotlin` passed offline; 93 JVM tests passed, Debug APK is 11,794,228 bytes with SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`, and Python host-evidence tests passed. This Cloud task has no `adb`, so it cannot provide API 26/36 process recovery evidence. A fresh PR CI/Formal run is required for the current commit.
- First post-change Formal run `46412334861` failed before KVM diagnostics on both APIs because the preflight step required `adb` before `ReactiveCircus/android-emulator-runner` added platform-tools to `PATH`. The requirement has been moved to the test step, where `adb` is used; the prior failure did not test KVM or emulator startup. A follow-up run is needed.
- Latest Formal run `46413128913` at HEAD `a5f56536f5319515159749b79f354643e2550602` passed KVM preflight and the connected suite on API 26/36 (12 tests reported, 7 normal tests executed, 5 host-only tests skipped as intended). Both API jobs then stopped before any host-controlled process recovery stage because `run_stage` expanded `argument_stage` in a same-command `local` declaration under `set -u`. This was a harness error, not a process-recovery result; API 26 artifact `15375203695` and API 36 artifact `15375847772` preserve the diagnostics. The declaration has been split so the dependent output path is assigned after the local arguments; `bash -n`, six host-evidence unit tests, and `git diff --check` pass. A new final-head CI/Formal run is required to establish recovery evidence.
- Formal run `46414144666` at HEAD `eafde95533dce6b3f99d5e0ef5bcaeee02e65616` passed KVM and connected-suite checks on both APIs. The first host stage failed on both APIs because the app UID cannot read `/proc/sys/kernel/random/boot_id`; API 26 artifact `15376530106` and API 36 artifact `15376600146` contain the instrumentation error and evidence. The host independently reads the emulator boot ID through ADB. The next fix passes that observed boot ID as a run-scoped instrumentation argument and uses it in process markers; no process recovery stage has yet passed.
- Formal run `46415184691` at HEAD `e1e28494ae33bcb3714483cf12c5ff42ec445505` passed KVM, connected instrumentation, and the initial normal process recovery on API 26/36, then entered interrupted recovery. The host's `adb exec-out run-as ... cat` returned exit code 0 with the remote `No such file` text while `RecoveryStarted` had not yet been published; the probe classifier treated that response as an available marker and JSON parsing failed. No interrupted-recovery success is claimed. The app marker was subsequently made atomic (fsync temporary file, then rename), but that change alone does not address adb's remote-command status behavior.
- Formal run `46416280369` at HEAD `946e7d18616e791c0ed408cf4ee64c27f6aa1f9e` passed KVM, connected instrumentation, and normal process recovery on API 26/36. Both reached the interrupted-recovery stage and failed on the same remote `run-as cat` response. The probe classifier now treats empty output and remote `No such file` as `marker_missing`, while preserving permission errors as `marker_query_failure`; regression cases cover remote failures reported with adb exit code 0. The fix has not yet been exercised on Android Formal.

## P-R6 — PARTIAL

The exported Room schema contains the commit and common-input sequence fields. Loading checks schema/policy versions, journal/checkpoint alignment, input row identity/content, and immutable account configuration. Instrumentation now deletes a persisted input row and verifies corruption is detected and a writer cannot append over the gap. Actual SQLite capacity exhaustion, read-only/write-denied storage, database-file corruption, unsupported policy/schema, and forward-migration tests remain pending.

## Local Cloud evidence (before the latest Instrumentation-only adjustment)

At HEAD `6e1b19d26d36b48eb9240fa63cdd076c7b4eab17`, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 93 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests: `NO-SOURCE`. Lint reported 0 errors and one `MissingApplicationIcon` warning. Debug APK: 11,794,228 bytes; SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. Latest-head Required CI run 46384815796 passed 4/4 after retrying the transient KSP plugin-resolution failure in its unit job. Formal run 46384815627 failed in the second process-interruption stage on API 26/36; standard connected tests reported 12 cases, 0 failures/errors, 5 skipped (the 5 host-gated process test methods) on both APIs. The first host-driven prepare/restart flow passed; the second interruption/restart flow did not complete. Artifacts: API 26 `15360327343`, API 36 `15361245405`. Formal preflight confirmed readable/writable `/dev/kvm` and usable KVM acceleration on both hosted runners. The current Instrumentation-only fix has compiled locally and awaits a fresh Formal run.


## Remaining acceptance gaps

- P-R5 second process death, recovery resume, and post-recovery audit remain unverified after the newly changed test-only kill mechanism.
- P-R6 disk-full, actual read-only/write denial, broad database corruption, unsupported policy/schema, and forward-migration tests remain pending.
- Do not treat this branch as `MARKETLAB_PHASE_2B2_COMPLETE`. P-R1/P-R2/P-R3 are implemented and their reported checks passed; P-R4 is partial, P-R5 is partial, and P-R6 is partial.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.
