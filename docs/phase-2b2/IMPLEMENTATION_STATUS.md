# Phase 2B-2 implementation status

**Status: PARTIAL; Draft review only. Not ready to merge.** This implementation began only after PR #5 was merged and the resulting `main` SHA, tree and Required CI were verified. It is limited to synthetic market events and virtual JPY ledger data.

## 2026-11-30 final remediation snapshot

PR #6 remains OPEN / Draft on `feature/phase-2b2-ledger-persistence`, based on main `7be004150d495736437b875961ca60cf35c572f2`. Latest source and test HEAD: `d3bf29733d070f7346f454023700f99a37fab492`. This update is limited to synthetic market data and the virtual JPY ledger. Overall status remains **PARTIAL** because P-R6 filesystem-level write denial and forward migration have not been verified.

- P-R1–P-R3: existing persistence, unified input journal, deterministic replay, and independent audit contracts retained.
- P-R4: PASS on API 26/36 in Formal run `46446799445`. The operation matrix logged 30 A–E cases per API for order acceptance, market/limit/stop fills, FIFO partial close, cancellation, expiry, and expiry-versus-fill. Recovery cancellation and recovery completion added 10 A–E cases per API. All pre-commit cases rolled back to the prior persisted revision/input; post-commit cases resolved as committed and retries were idempotent.
- P-R5: PASS on both APIs in the same run. Connected suite: 18 tests reported, 13 executed, five host-only methods skipped, zero failures/errors. Host stages separately passed in order: `prepare`, `restart-completed`, `interrupt-prepare`, `recovery-start-committed`, `resume-completed`. RecoveryStarted was durable at revision/sequence 19; host process termination observed the PID disappear. Each API used five distinct PIDs. API 26: 5670, 5770, 5873, 5978 (terminated), 6097. API 36: 5372, 5446, 5519, 5595 (terminated), 5684.
- P-R6-A: PASS for isolated real SQLite `SQLITE_FULL` at account creation and existing-account update on both APIs. Creation left zero durable rows and returned `NotCommitted`; update retained revision/input sequence 6 and the prior ledger. The original writer remained halted after capacity release. `restoreLedger` replay and independent audit succeeded before the restored state was usable. SQLite/Room also logged `cannot rollback - no transaction is active` after SQLite had auto-rolled back; the commit was classified `NotCommitted` and durable state remained valid.
- P-R6-B: PARTIAL. A real SQLite `OPEN_READONLY` connection produced `SQLITE_READONLY` (`attempt to write a readonly database`), with memory and durable state unchanged and restore/replay/audit passing. Filesystem permission-denied behavior was not tested; connection-level read-only is not evidence of a filesystem denial.
- P-R6-C: PASS for tested malformed checkpoint/input sequence/revision/JSON and unsupported ledger schema, policy, and future Room `user_version` fixtures. Loads failed closed as corrupt/unavailable; no account reset or zero-balance initialization occurred.
- P-R6-D: NOT RUN. The current v1 Room schema is still an unmerged Draft schema and has no production migration path. No product schema changes or test-only forward migration were added. P-R6 and overall Phase 2B-2 therefore remain PARTIAL.
- Required CI PR run `46446799422`: Build, Lint, Unit, Security 4/4 PASS. Android Formal PR run `46446799445`: API 26 and 36 PASS. Artifacts: API 26 `15391514694`; API 36 `15392751985`.
- Codex Cloud offline command `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:compileDebugAndroidTestKotlin` passed: JVM 93/93; app unit test `NO-SOURCE`; instrumentation compiled; lint 0 errors and one existing `MissingApplicationIcon` warning. Debug APK: 11,794,228 bytes, SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. Formal-evidence helper tests: 8/8.

The Formal workflow validated emulator KVM acceleration on both APIs. No production-code change resulted from the two failed fixture-only assertions at earlier heads. Historical intermediate runs below are retained as debugging history; this snapshot supersedes their pending/partial statements.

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

## P-R4 — PASS on HEAD `d3bf29733d070f7346f454023700f99a37fab492`

The test-only Room fault injector covers A–E: before transaction; after input-journal write; after financial-journal write; after checkpoint/revision update but before commit; and after commit before response. Formal run `46446799445` recorded 40 passing rows per API (80 total):

| Operation | API 26 | API 36 | Notes |
| --- | --- | --- | --- |
| Order acceptance | A–E PASS | A–E PASS | Ordinal, input and revision unchanged on rollback; committed retry is idempotent. |
| Market, limit and stop fills | A–E PASS | A–E PASS | Three orders fill from one synthetic market event; no partial event persistence. |
| FIFO partial close | A–E PASS | A–E PASS | Two lots, one profitable and one losing allocation; one settlement totals `-6 JPY`; remaining quantity and cash reconcile. |
| Cancellation | A–E PASS | A–E PASS | Uncommitted cancellation remains unapplied; committed command retry adds no duplicate input. |
| Expiry | A–E PASS | A–E PASS | Multiple orders expire together; before/at/after virtual-time behavior is also covered by JVM tests. |
| Expiry versus quote | A–E PASS | A–E PASS | Expired order does not fill from the competing quote. |
| Recovery cancellation | A–E PASS | A–E PASS | Partial recovery resumes; two old pending orders are cancelled once. |
| Recovery completion | A–E PASS | A–E PASS | Completion retries safely after each boundary; old orders do not return. |

For A–D, instrumentation confirmed the injected boundary, unchanged durable checkpoint/revision/input sequence, no partial financial entries, successful deterministic replay, and independent ledger audit. For E, it confirmed one committed transition, durable state equal to memory, and no second transition on retry. Each of the six standard operations produced five boundary log rows per API; recovery cancellation/completion produced five each per API. Artifacts contain the per-case revision, input sequence and outcome logs.

## P-R5 — PASS on HEAD `d3bf29733d070f7346f454023700f99a37fab492`

Formal run `46446799445` passed API 26 and API 36. Connected tests reported 18 total, 13 executed, five host-only process methods skipped, and zero failures/errors per API. Host-controlled stages separately passed in order (`prepare`, `restart-completed`, `interrupt-prepare`, `recovery-start-committed`, `resume-completed`). Stage markers match the same workflow run, attempt, API, testRunId, account, boot ID and HEAD; all five process PIDs differ on each API. API 26 PIDs: 5670, 5770, 5873, 5978 (intentionally terminated), 6097. API 36 PIDs: 5372, 5446, 5519, 5595 (intentionally terminated), 5684. `RecoveryStarted` was durable at revision/sequence 19 on both APIs; the host observed the process alive before termination and absent afterward. The distinct final process replayed, audited, completed recovery, cancelled old pending orders once, and opened a new synthetic session. Artifacts: API 26 `15391514694`, API 36 `15392751985`.

## Formal remediation history (latest results are recorded above)

- Removed the `rg` dependency and stopped relying on `adb logcat -c`; recovery evidence is keyed by a unique GitHub run/attempt/API/run ID and checked against the PR head SHA.
- Added bounded ADB readiness checks for the selected serial, boot state/identity, Android API, installed package, and instrumentation runner. A changed emulator boot identity invalidates prior in-run evidence.
- Added explicit classifications for absent markers, marker-command failures/timeouts, ADB communication failure, emulator offline, and invalid/stale markers. Interruption cleanup is bounded and preserves the original failure.
- Connected XML validation requires the entire declared connected test set and exactly the five host-only process methods to be reported as skipped; the latest suite executes 13 connected tests. Host stages are separately required and recorded as JSON.
- Local Cloud verification after the changes: `clean :app:assembleDebug :core:test :app:lintDebug :app:compileDebugAndroidTestKotlin` passed offline; 93 JVM tests passed, Debug APK is 11,794,228 bytes with SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`, and Python host-evidence tests passed. This Cloud task has no `adb`, so it cannot provide API 26/36 process recovery evidence. A fresh PR CI/Formal run is required for the current commit.
- First post-change Formal run `46412334861` failed before KVM diagnostics on both APIs because the preflight step required `adb` before `ReactiveCircus/android-emulator-runner` added platform-tools to `PATH`. The requirement has been moved to the test step, where `adb` is used; the prior failure did not test KVM or emulator startup. A follow-up run is needed.
- Latest Formal run `46413128913` at HEAD `a5f56536f5319515159749b79f354643e2550602` passed KVM preflight and the connected suite on API 26/36 (12 tests reported, 7 normal tests executed, 5 host-only tests skipped as intended). Both API jobs then stopped before any host-controlled process recovery stage because `run_stage` expanded `argument_stage` in a same-command `local` declaration under `set -u`. This was a harness error, not a process-recovery result; API 26 artifact `15375203695` and API 36 artifact `15375847772` preserve the diagnostics. The declaration has been split so the dependent output path is assigned after the local arguments; `bash -n`, six host-evidence unit tests, and `git diff --check` pass. A new final-head CI/Formal run is required to establish recovery evidence.
- Formal run `46414144666` at HEAD `eafde95533dce6b3f99d5e0ef5bcaeee02e65616` passed KVM and connected-suite checks on both APIs. The first host stage failed on both APIs because the app UID cannot read `/proc/sys/kernel/random/boot_id`; API 26 artifact `15376530106` and API 36 artifact `15376600146` contain the instrumentation error and evidence. The host independently reads the emulator boot ID through ADB. The next fix passes that observed boot ID as a run-scoped instrumentation argument and uses it in process markers; no process recovery stage has yet passed.
- Formal run `46415184691` at HEAD `e1e28494ae33bcb3714483cf12c5ff42ec445505` passed KVM, connected instrumentation, and the initial normal process recovery on API 26/36, then entered interrupted recovery. The host's `adb exec-out run-as ... cat` returned exit code 0 with the remote `No such file` text while `RecoveryStarted` had not yet been published; the probe classifier treated that response as an available marker and JSON parsing failed. No interrupted-recovery success is claimed. The app marker was subsequently made atomic (fsync temporary file, then rename), but that change alone does not address adb's remote-command status behavior.
- Formal run `46416280369` at HEAD `946e7d18616e791c0ed408cf4ee64c27f6aa1f9e` passed KVM, connected instrumentation, and normal process recovery on API 26/36. Both reached the interrupted-recovery stage and failed on the same remote `run-as cat` response. The probe classifier now treats empty output and remote `No such file` as `marker_missing`, while preserving permission errors as `marker_query_failure`; regression cases cover remote failures reported with adb exit code 0. The fix has not yet been exercised on Android Formal.
- Formal run `46417948125` at HEAD `c54ae2108677ffb4354346768a1c7003f1e96c2b` passed KVM, connected tests, normal process replacement/recovery, and interrupted-account preparation on both APIs. Its PID absence result was invalid because the parser read the first whitespace column rather than the labeled `PID` column. That failure drove the process-table parser correction.
- Follow-up Formal run `46419678864` at HEAD `3bddf271f10241ea528a96c3f8f33d9b60259ccd` passed API 26 and 36. The host parses Android's `PID` header, saves process-table/logcat diagnostics, verifies the interrupted process is present before host termination and absent after, then verifies recovery from a distinct process. Stage evidence is tied to the same GitHub run, attempt, API, testRunId, account, and HEAD. The subsequent final-head run is recorded below.

## P-R6 — PARTIAL

- **P-R6-A capacity exhaustion: PASS.** On API 26/36, isolated `PRAGMA max_page_count` fixtures produced real SQLite error code 13 (`SQLITE_FULL`) during both account creation and existing-account update. Creation returned `NotCommitted` and left no checkpoint/input rows. Update retained the previous revision/input sequence and ledger state; the original writer stayed halted after capacity release. The restored ledger passed replay and independent audit before use. SQLite automatically rolled back and Room's cleanup logged `cannot rollback - no transaction is active`; the persisted state remained intact and classified NotCommitted.
- **P-R6-B write rejection: PARTIAL.** An actual SQLite `OPEN_READONLY` connection generated `SQLITE_READONLY` and left both memory and durable state unchanged; replay/audit passed after read-only mode was removed. This does not test OS filesystem permissions/SELinux denial, which remains NOT RUN.
- **P-R6-C corruption/version: PASS for listed fixtures.** Input sequence gap, revision mismatch, invalid snapshot JSON, unsupported ledger schema/policy, and a future Room `user_version` failed closed in instrumentation on both APIs. They were not treated as NotFound, no account was reset or initialized, and persisted corruption remained present for diagnosis. The broader corruption surface is not exhaustively tested.
- **P-R6-D forward migration: NOT RUN.** The current Room v1 schema is an unreleased Draft schema with no explicit migration route. No product migration or isolated forward-migration fixture was added. No claim is made about any future schema migration.

The overall P-R6 result stays PARTIAL until actual filesystem-level write denial and an explicit isolated forward-migration test are addressed.

## Latest verification

- Source/test HEAD `d3bf29733d070f7346f454023700f99a37fab492`, tree `79831380d3b2900abb2f92106ce6753f33f963a8`, based on main `7be004150d495736437b875961ca60cf35c572f2`. PR #6 was OPEN / Draft / unmerged at the time of these checks.
- Required CI PR run `46446799422`: Build, Lint, Unit, Security 4/4 PASS. Android Formal PR run `46446799445`: API 26/36 PASS.
- Cloud offline clean build/test/lint/instrumentation compilation passed on this source tree. JVM 93/93, app unit task `NO-SOURCE`, Lint 0 errors and one existing `MissingApplicationIcon` warning. APK 11,794,228 bytes; SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. Formal evidence helper tests 8/8; `git diff --check` passed.
- Formal artifacts: API 26 `15391514694`, API 36 `15392751985`. Both contain the connected XML, A–E operation/storage logs, KVM diagnostics, five process markers, host process tables, and process-stage JSON. KVM acceleration was usable on both hosted runners.
- A subsequent report-only commit may change the PR HEAD SHA without changing app/test source. Check the live PR body and checks for the current head before treating any result as a latest-head verification.

## Local Cloud evidence (before the latest Instrumentation-only adjustment)

At HEAD `6e1b19d26d36b48eb9240fa63cdd076c7b4eab17`, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 93 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests: `NO-SOURCE`. Lint reported 0 errors and one `MissingApplicationIcon` warning. Debug APK: 11,794,228 bytes; SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. Latest-head Required CI run 46384815796 passed 4/4 after retrying the transient KSP plugin-resolution failure in its unit job. Formal run 46384815627 failed in the second process-interruption stage on API 26/36; standard connected tests reported 12 cases, 0 failures/errors, 5 skipped (the 5 host-gated process test methods) on both APIs. The first host-driven prepare/restart flow passed; the second interruption/restart flow did not complete. Artifacts: API 26 `15360327343`, API 36 `15361245405`. Formal preflight confirmed readable/writable `/dev/kvm` and usable KVM acceleration on both hosted runners. The current Instrumentation-only fix has compiled locally and awaits a fresh Formal run.


## Remaining acceptance gaps

- P-R6 filesystem permission-denied write behavior was not exercised; the successful test is specifically a read-only SQLite connection.
- No explicit test-only forward migration was run, and no released schema migration is defined. Future migration compatibility remains unverified.
- Do not claim `MARKETLAB_PHASE_2B2_COMPLETE`: P-R6 is partial despite P-R1–P-R5 and the tested P-R6-A/C cases passing.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.

## P-R6-D isolated migration — PARTIAL (2026-12-01 JST)

At source/test HEAD `be63c571edb11433c3b776d3045f92a1620b8a80`, an androidTest-only Room v2 uses the product v1 entities plus a test metadata table and an explicit test-only Migration(1, 2). No product database version or migration was changed. API 26 and 36 executed the successful migration, missing migration, and injected exception after DDL. Missing-migration and injected-failure cases reopened v1 with identity hash, saved rows and revision/input sequence 15 intact; replay and audit passed. API 36 Formal attempt 1 artifact `15427739737`; API 26 attempt 2 artifact `15428292945`; API 26 attempt 1 failed before tests because KSP plugin resolution failed (artifact `15426909174`). Required CI PR run `46523376655` passed 4/4. Formal run `46523376584` was retried once for the failed API 26 job. Each API reported 21 connected cases, 16 executed and five host-only skips; host recovery stages ran separately.

This is not P-R6-D COMPLETE: successful migration does not explicitly compare pre/post sqlite_master index definitions or separately call the audit API on the reloaded v2 snapshot, and the final fixture changes were compiled after the preceding offline clean build. Room schema validation and `VirtualLedger.replay` did pass for the v2 snapshot; replay itself invokes the independent auditor. Record exact source/test HEAD when interpreting evidence. P-R6-B Room write-transaction behavior under OS denial remains unproven. No product migration is supplied; overall PR remains PARTIAL and Draft.

### D-E1–D-E5 evidence closure work

The final fixture explicitly compares each product-table SQLite index name, CREATE SQL (including NULL autoindexes), uniqueness, origin, and ordered columns across v1/v2. The post-migration checkpoint and both journals are reloaded from v2, decoded and compared to the replayed snapshot; `VirtualLedger.replay` returns the independent audit, which is explicitly checked for valid and empty errors. A separate direct `LedgerAuditor` call remains unavailable: it is internal to core, and exposing it or using reflection was not authorized. Replay does execute that independent auditor against the reloaded data.

Cloud offline clean command from the instruction passed with the final test code in the worktree based on `be63c571edb11433c3b776d3045f92a1620b8a80`: 67 tasks executed; JVM 93 tests, 0 failures/errors/skips; app unit tests NO-SOURCE; Debug, Lint and instrumentation compilation passed. Lint has one existing MissingApplicationIcon warning. APK SHA-256 `44038ee56ebeaff36289ce2db1e06147ef85acfafb65bfc3c8d2e3a11790656f`. The commit containing this evidence and the changes must be verified separately on API 26/36 and Required CI; current run IDs are recorded in the PR body after completion. P-R6-B Room update transaction under OS-level denial remains unproven. Overall PR remains Draft / PARTIAL pending independent review.
