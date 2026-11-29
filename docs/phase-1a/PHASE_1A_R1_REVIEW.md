# Phase 1A-R1: Market data contract hardening

**Status:** implementation and regression tests completed on the existing PR #3 branch. The PR remains Draft; this note does not authorize live market data, trading features, Draft removal, or merge.

## Time and freshness (F-01)

Every quote distinguishes:

1. `marketTime`: source/exchange event time.
2. `generatedAt`: when the source generated the quote.
3. `receivedAt`: local wall-clock receipt time.
4. `receivedElapsedNanos`: local monotonic receipt time.

Market age is computed as `now - marketTime`. Source transport delay is computed independently as `receivedAt - generatedAt`. Age since receipt is computed from monotonic elapsed time. Freshness uses the conservative maximum of market age and monotonic receipt age; generation-to-receipt delay has a separate maximum. Defaults remain 5 seconds fresh, 30 seconds stale, and 5 seconds maximum source-to-receipt delay. These are MarketLab policy defaults, not provider promises.

Missing market/generation time yields unavailable data. A future market timestamp, source generation after receipt, wall time before receipt, monotonic time before receipt, or wall-clock observation moving backwards relative to the captured snapshot fails closed. A consumer must not manufacture a source time from receipt time.

## Current execution snapshot and acceptance cursor (F-02/F-03)

`QuoteReadiness` is display/state output only; it is not accepted by the execution gate. Each fill decision must pass a newly captured `MarketDataSnapshot` that atomically contains source, pair, session, latest quote identity, connection, market state, gap state, revision, wall/monotonic observation times and source-local event cursor. Snapshots older than 250 ms are rejected by the default execution contract. The consumer obtains that snapshot immediately before each virtual fill decision.

An order acceptance captures an `AcceptedOrderPosition` from the same state observation. A candidate quote must match its source, pair and session; be the pinned latest quote; have fresh, open and gap-free state; and carry a later source-local event ordinal than the order cursor. Its market, generation and receipt times cannot precede acceptance; receipt monotonic time must strictly advance. Equal wall timestamps can pass only when the event ordinal and monotonic receipt prove the quote was generated/received after acceptance. Unknown order cursor rejects.

Event ordinals are assigned locally by a provider adapter and increase monotonically across its sessions. Provider sequence numbers may reset only after the adapter starts an explicit new session. The current contract has no order-writing API; this gate is a prerequisite contract for a future virtual simulator.

## OHLC watermarks, holes and interruptions (F-04)

OHLC windows remain UTC-aligned and half-open. A watermark must be monotonic. Passing a window end finalizes its candle. Coverage cursor continues after finalization: advancing or receiving later windows emits `MissingPeriod` for fully unobserved intervals even when there is no open candle. No empty candle, carry-forward OHLC or volume is synthesized.

`CandleFinalization` distinguishes `OPEN`, `WATERMARK`, and `SESSION_INTERRUPTED`; `isFinal` means the value will no longer change, while `SESSION_INTERRUPTED` explicitly marks an incomplete window. `CandleUpdate.Unavailable` distinguishes market closure, data gap, transport disconnection and reconnect. Missing intervals retain a cause (`NO_QUOTES`, `MARKET_CLOSED`, `DISCONNECTED`, `SOURCE_GAP`, or `RECONNECT`). A quote for a watermark-confirmed or interrupted window is rejected before it can mutate sequence/gap state.

Market closure is a market state, not a transport gap. It interrupts the current candle and prevents quotes from being merged across the closed interval. Missing data and transport loss have separate reasons and must recover on a fresh valid quote before new OHLC aggregation.

## Source lifecycle and event ordering (F-05/F-06)

`MarketDataSource.events` is a multicast read-only Flow. All collectors observe the same ordered events. `start()` is idempotent while a session is active. A finite synthetic replay returns after its final event and moves to `STOPPED`. `stop()` is a session fence: after it returns, no additional event from that session may be published. Cancellation also fences the active session. Every quote, state, availability and gap event carries source, pair, session and event ordinal; stale-session events are rejected by the consumer.

`QuoteSequenceGuard` is the shared structural quote gate used by OHLC. It compares decimal values numerically (`BigDecimal.compareTo`) so representational scale differences do not defeat duplicate detection. A duplicate update is rejected; reversed market time, non-advancing monotonic receipt, event ordinal or provider sequence is rejected. An equal market timestamp with changed price requires a strictly advancing provider sequence plus later local event/receipt order. Sequence reset requires `beginSession`.

`markGap` blocks execution and OHLC continuity. A structurally valid but stale, closed, unknown-time or otherwise ineligible quote does not clear the gap. Only a fresh `OPEN` quote in the active session recovers it. After reconnection, the old quote cursor is discarded, the new session remains unavailable until a valid fresh quote arrives, and bars retain their session identity.

## Regression evidence map

| Finding | Regression coverage |
|---|---|
| F-01 | Time-separation and delay assessment, unknown/future timestamps, wall and monotonic regression, restart clock continuity |
| F-02 | No `QuoteReadiness` execution overload; stale snapshot/context, connection, status, gap, latest quote, source/pair/session are rechecked |
| F-03 | Equal timestamp fill requires later event ordinal and monotonic receipt; missing/equal order cursor fails closed |
| F-04 | Monotonic watermarks, gaps after finalization, late-quote rejection, incomplete session bars, close/gap/disconnect cause separation |
| F-05 | Idempotent concurrent start, stop barrier, cancellation, finite completion, multicasting, restart session isolation |
| F-06 | Scale-equivalent duplicate, same-time ambiguity, market and receive reversal, per-session sequence reset, fresh-only gap recovery, OHLC shared gate |

## Codex Cloud verification

The following commands ran in the active Codex Cloud workspace after sourcing the established configuration; no SDK, JDK, Gradle distribution or dependency was manually installed or repaired:

```text
source scripts/codex-cloud-env.sh
bash scripts/verify-environment.sh
java -version
./gradlew --version
./gradlew --offline --no-daemon --no-parallel clean :app:assembleDebug :app:lintDebug :app:testDebugUnitTest :core:test
```

At task start, all configured locations already existed: `/workspace/toolchains/temurin-17`, `/workspace/Android/Sdk`, `/workspace/.cache/marketlab/gradle`, `/workspace/.cache/marketlab/android-user`, and `/workspace/.cache/marketlab/tmp`. Environment verification reported Temurin 17.0.21.1+2, Gradle 8.13, Android API 36, and Build Tools 36.0.0. The verifier confirmed the Gradle wrapper checksum and the configured cache paths. `/dev/kvm` is unavailable in this Cloud sandbox; Android Formal runs on GitHub-hosted runners.

The offline clean build completed successfully with 56 actionable tasks. The core JVM suite executed 30 tests: 30 passed, 0 failed, 0 errors, 0 skipped. `:app:testDebugUnitTest` was `NO-SOURCE`, so it is not counted. Android Lint completed with 0 errors and 1 `MissingApplicationIcon` warning. The generated debug APK was 11,199,764 bytes with SHA-256 `90fe883f6cef5d2ce076e5c3b3e47345fce6bcd4278f802bdab0285db8bef439`.

This verifies the configured toolchain and offline dependency cache were usable without manual reinstallation. It does not distinguish environment setup automatically rerun during provisioning from cache reuse because the complete setup phase log is not available. Final GitHub Required CI and Android Formal results must be read against the published PR head; the PR remains Draft regardless of those results.

## Phase 1A-R2 follow-up

- **R2-01:** replay state transitions now require the exact caller session generation. Reconnect activation checks the old session and swaps to the new session atomically under the lifecycle mutex. Replay number is captured per start (not read later from shared state), and cleanup only stops the exact session owned by that replay. Internal suspend checkpoints allow a deterministic stop/restart race test; the test holds the old run before reconnect activation, starts and holds a new run, then resumes the old generation and verifies it emits no stale connection or stop event.
- **R2-02:** `QuoteSequenceGuard` rejects unstarted/mismatched sessions before inspecting quote ordering fields. `CandleAggregator` validates pair/source/session and session-switch eligibility before consuming event ordinals or mutating candle/gap state. High-ordinal wrong-pair/source/session events and an invalid session switch are followed by a lower-ordinal valid quote to prove the stream cursor and bar remain usable.
- **R2-03:** integration tests collect the real synthetic source Flow into `CandleAggregator`. They verify CONNECTED precedes the first quote; independent golden OHLC values for 1m, 5m, 15m and 1h; market closure, gap, disconnection, reconnection and old-session rejection; and deterministic replay.

The Cloud JVM regression suite now executes 36 tests, including these R2 checks and the existing F-01 through F-06 cases. Full final-head Cloud offline clean/Debug/Lint and GitHub CI/Formal results are tracked after publishing this R2 candidate; no phase integration is inferred from local tests.
