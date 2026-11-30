# Phase 2B-2 implementation status

**Status: PARTIAL; Draft review only. Not ready to merge.** This implementation began only after PR #5 was merged and the resulting `main` SHA, tree and Required CI were verified. It is limited to synthetic market events and virtual JPY ledger data.

## Implemented in this branch

- A Kotlin/JVM snapshot codec uses `BigDecimal` and `Instant` serializers and adds a durable-commit callback to the existing ledger. Candidate state becomes visible in memory only after the callback returns; a failed write halts the in-memory ledger until reload.
- Restore independently audits accounting entries, checks synthetic input bodies against their event identities/fingerprints, starts the feed stopped without a current quote, and writes recovery cancellations for pending orders from the prior process generation.
- The Android Room adapter uses exported schema version 1, separates schema and policy versions, stores financial values in text JSON rather than SQLite `REAL`, and atomically appends ledger entries and full synthetic input events with the checkpoint in one SQLite transaction. Loading verifies the stored rows and checkpoint agree. There is no destructive migration fallback.
- JVM regression coverage includes exact-value snapshot round-trip, storage failure fail-closed behavior, journal audit on restore, pending-order recovery cancellation, and unavailable valuation after restart. Android instrumentation covers database close/reopen, exact JPY balance and synthetic input restoration, and rejection of new orders until a fresh feed starts.

## Local Cloud evidence

On the implementation working tree, before commit, `source scripts/codex-cloud-env.sh && ./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :core:test` passed. JVM: 88 tests, 0 failures, 0 errors, 0 skipped. Android app unit tests are `NO-SOURCE`; the persistence Instrumentation Test compiled but was not executed locally. Lint reported 0 errors and one existing `MissingApplicationIcon` warning. Debug APK: 11,745,076 bytes; SHA-256 `70e18fce70dd7db4ad7320d1e04e1463296060684ec8880598950c9a07a7dd2b`.

## Remaining acceptance gaps

- The Android persistence instrumentation has compiled but has not yet executed on API 26 and API 36 in Formal CI.
- The test covers database close/reopen, not actual application process termination and relaunch. That recovery claim remains unverified.
- Recovery audits the financial ledger and verifies persisted input identities, but does not yet replay a single combined ordered stream of market inputs and virtual commands from account creation. Crash/retry testing at each transaction boundary, disk-full/read-only injection, migration-forward tests, and concurrent writer tests are also incomplete.
- Do not treat this branch as `MARKETLAB_PHASE_2B2_COMPLETE` until these gaps are addressed and all required evidence is tied to the same final HEAD.

No real-market data, external service, credentials, real orders, deposits, payments, or Phase 3 capability is included.
