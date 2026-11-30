# Phase 2B-2: Local virtual-ledger persistence and recovery

**Status:** Design only. Implementation is gated on PR #5 being merged and the merged `main` SHA, tree, and Required CI being verified. This document authorizes no merge of Phase 2B-2.

## Scope and safety boundary

Persist only synthetic market input, virtual JPY accounts, virtual orders, fills, lots, allocations, settlements, and recovery evidence on the Android device. The pure Kotlin/JVM `:core` module remains independent of Android and storage. Android persistence is an adapter/data-layer concern. There is no network access, real-market input, broker or payment capability, credential storage, external account, server sync, cloud backup, production trading UI, or real-money path. SAF-001 through SAF-010 remain binding.

The persisted input is an explicitly identified synthetic event stream plus virtual commands. A provider or event not identified as `QuoteSource.Synthetic` is rejected at the core execution boundary and is never persisted. Device-local storage is not a claim of venue execution or financial custody.

## Proposed component boundaries

1. `:core` owns immutable input commands/events, order and ledger policies, deterministic reduction, journal audit, replay, and a storage-neutral commit batch. It does not import Android, Room, SQLite, or coroutine Android APIs.
2. The Android data layer owns Room entities/DAOs, schema migrations, transaction execution, and mapping between database rows and versioned core records. Room is the leading candidate, subject to the implementation branch verifying the pinned dependency against the checked-in toolchain and running API 26/36 persistence instrumentation.
3. A single-writer account coordinator serializes commands per virtual account. Its durable boundary accepts a proposed batch and atomically commits journal rows, account cursor/idempotency keys, and a derived checkpoint. Only after commit succeeds does the coordinator publish the committed state/result to observers.
4. The append-only journal is authoritative. A snapshot/checkpoint is an acceleration hint and is always checked against journal sequence, hash, policy version, and account identity before it is used.

The current in-memory reducer mutates its state during command handling. It must not simply be wrapped in a database transaction and described as atomic: if storage fails, that could leave memory ahead of disk. Before implementation acceptance, either refactor reduction to `prepare(current, input) -> ProposedCommit` plus `applyCommitted(proposed)` after durable success, or use an equivalently proven staging mechanism that cannot publish or retain proposed state on persistence failure. The chosen design must be tested with failure injection at each commit boundary.

## Durable record model

The logical journal stores a monotonically increasing per-account sequence and globally unique event ID. Every record carries account ID, record kind, schema version, financial policy version, synthetic source/scenario/seed, pair, session and event cursor where applicable, virtual time, deterministic command/event identity, and canonical payload. The record set includes:

- account creation and initial virtual JPY funds;
- accepted/rejected order commands and idempotency key plus canonical request fingerprint;
- synthetic input events, including the event cursor and a digest of canonical contents;
- order state transitions and their causal record IDs;
- fills, trigger evidence, FIFO allocations, settlements, exact pre-rounding P/L, rounded JPY posting and rounding rule;
- recovery cancellation of pending orders from a process-ended execution session;
- committed input cursor and optional snapshot/checkpoint metadata.

Amounts, prices, and exact P/L are serialized as canonical base-10 decimal strings (unscaled integer plus scale is an acceptable equivalent). Parsing rejects non-canonical or out-of-range values; SQLite `REAL`, `Float`, and `Double` are forbidden for financial values. Quantities remain positive integral base units. JPY settlement remains exact allocation sum followed by one `HALF_UP` whole-yen rounding per settlement, fees and slippage remain zero, and realized negative balances remain valid.

## Room and schema policy

Room is preferred over hand-written SQLite mapping if its versioned API remains compatible. The project currently targets AGP 8.13.2, Kotlin 2.2.21, compile SDK 36, min SDK 26, and Gradle 8.13. The official AndroidX release page lists stable Room 2.8.5 and says Room 2.8 raises its library minSdk to API 23; this is compatible with the app's API 26 floor. The KSP official release list maps KSP `2.2.21-2.0.5` to Kotlin 2.2.21. The Room Gradle plugin requires AGP 8.4 or newer, so the current AGP meets that stated minimum. Thus the initial candidate pins are Room 2.8.5 and KSP 2.2.21-2.0.5, with no toolchain upgrade. This is a source-based compatibility assessment, not yet an actual build proof.

References (official sources, checked for this design):

- [AndroidX Room release notes](https://developer.android.com/jetpack/androidx/releases/room)
- [Room database migrations](https://developer.android.com/training/data-storage/room/migrating-db-versions)
- [Kotlin Symbol Processing releases](https://github.com/google/ksp/releases)

Schema version and financial policy version are separate fields. The initial schema is exported and checked into the repository. Every schema upgrade uses an explicit, tested migration. Destructive migration fallback is disabled. Unknown newer schema or unsupported financial policy fails closed and preserves the database; no auto-reset, silent downgrade, zero-balance substitution, or recalculation of historical realized P/L is allowed. A future financial-rule change requires a new version and an explicit compatibility/replay decision.

## Atomic write protocol

For each account input, the single writer performs the following protocol:

1. Read the current committed account cursor and state under the account writer lock.
2. Reject an already-used command/event identity if its canonical fingerprint differs. An identical committed input returns its prior result without a second posting.
3. Ask the pure core reducer for a proposed journal suffix, new cursor, and derived state; run the independent journal auditor against the proposed result.
4. In one database transaction, append all journal records, update the unique input cursor/idempotency index, and replace the checkpoint projection. Constraints enforce unique account sequence, event IDs, fill IDs, settlement IDs, and input identities.
5. Commit the DB transaction. Only after success, replace/publish the in-memory committed state and return success.

On transaction failure, discard the proposal and retain the prior in-memory committed state. On process death before DB commit, SQLite recovery leaves the prior transaction state and the input can be retried. On death after commit but before response, the retry finds the committed idempotency record and returns the prior result. A retry must not create a second fill, allocation, settlement, balance posting, or recovery cancellation. An inability to determine commit outcome requires reload and audit from durable data before accepting more inputs.

If an architecture cannot make the core state follow this commit protocol without memory/disk divergence, implementation stops for redesign; a revision counter or UI-level mutex alone is not proof of atomicity. Multiple writers for one account are prevented by the account coordinator and reinforced by a transactional compare-and-set on the last committed sequence/cursor.

## Startup, replay, and recovery

Startup opens the versioned database, validates schema and supported financial policy, loads the journal from the last verified checkpoint boundary, and replays the journal through the pure core reducer. It independently audits journal order, IDs, event fingerprints, orders/transitions, fills, FIFO lots, settlements, cash, and policy data. Reconstructed balances, realized P/L, open lots, order states, and cursor must match any checkpoint; a checkpoint never overrides journal evidence.

After successful validation, the account may be available for local history and virtual balance display, but feed state starts `STOPPED`/unavailable. Persisted prices are historical evidence only: they cannot become a current quote, mark a position, satisfy order readiness, or execute an order after restart. Open lots remain open. While no fresh eligible synthetic quote exists, unrealized P/L and net assets for accounts with open lots are `Unavailable`, not zero.

Each process execution receives a new execution-session generation. Pending orders tied to the ended generation are not carried into a new active feed. Startup writes an idempotent, explicit recovery-cancel journal event for each such pending order, keyed by account, old generation, order, and recovery operation. These events are committed atomically before the account is reported ready for new orders. A failed recovery commit leaves the account unavailable for new fills. No offline or missed quote is inferred and no fill is synthesized during recovery.

## Corruption and fail-closed behavior

Database-open/read errors, disk-full/write errors, missing or duplicate sequence/event IDs, bad decimal encodings, broken hash/fingerprint or causal links, invalid event order, unknown schema/policy, replay/audit mismatch, or checkpoint disagreement place the affected account in an explicit unavailable/integrity-failed state. New order acceptance and fills stop. Existing records are retained for diagnosis. Recovery must not delete, reset, fabricate, clamp, or silently repair them. A retry is limited to transient storage errors after reloading and revalidating the durable cursor; it may not relax invariants.

## Verification contract for the implementation phase

### JVM/core

- Canonical decimal serialization round trips preserve numerical value, scale policy, and exact ledger outcomes; malformed encodings and floating-point paths are rejected.
- Replay reconstructs cash (including negative cash), realized P/L, open/partially closed FIFO lots, all order states, cursors, policies, and idempotency records.
- Identical event/command replay is idempotent; conflicting same-key payloads fail closed; settlement and allocation totals remain independently auditable.
- Unknown versions, absent/duplicated/reordered/corrupted records, and checkpoint mismatch are rejected without manufacturing a valid account.
- Same committed input sequence yields deterministic journal and final state.

### Persistence failure injection

- Kill/fail before transaction, after each row group, at transaction rollback, after commit before response, and during reload.
- Reopen and retry after each case; prove no duplicate fill, settlement, cash posting, or recovery cancel.
- Simulate disk-full and read-only/open failures; prove in-memory state does not advance beyond the committed DB cursor.
- Exercise multiple attempted writers for one account and verify serializable sequence/idempotency behavior.

### Android

- Run dedicated persistence Instrumentation Tests on API 26 and 36 for Room transaction rollback/commit, close/reopen, migrations, exact text decimals, and recovery cancellation.
- Distinguish database close/reopen from actual process termination/relaunch. If a test harness cannot prove real process termination and recovery on both supported API levels, report that portion as PARTIAL.
- Android app-name/safety-display instrumentation is not evidence of persistence correctness.

### Delivery

Cloud offline clean build, JVM tests, Debug APK, Lint, Required CI 4/4, API 26/36 persistence Formal, SAF-001 through SAF-010 review, and one matching final HEAD are required. Phase 2B-2 is delivered as a separate Draft PR only; its merge is not authorized by this design.

## Explicit exclusions and stop conditions

No real market data, real quote storage/display/use, GMO connection or inquiry, non-JPY conversion, leverage, margin, liquidation, swap, advanced order types, production trading UI, always-on service, server/cloud sync, AI trading, real-money path, credentials, deposits/withdrawals/payments, paid service, or Phase 3. Stop if transaction atomicity, independent accounting invariants, crash recovery, version handling, or SAF boundaries cannot be established. No PR #5 or Phase 2B-2 merge is authorized by this document.
