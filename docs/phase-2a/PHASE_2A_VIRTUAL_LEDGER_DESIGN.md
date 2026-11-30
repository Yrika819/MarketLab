# Phase 2A: Synthetic-only virtual execution and JPY ledger design

**Status:** Phase 2A-R1 limited accounting corrections are authorized on PR #4. The scope remains synthetic-only. PR #4 merge is separately conditional on same-HEAD evidence and the 2026-11-30 15:00 JST cutoff.

## Scope and hard boundary

Phase 2A is a pure Kotlin/JVM deterministic simulation core. It consumes only explicitly identified synthetic market data, has no Android dependency, network client, persistence backend, broker integration or order endpoint, and cannot emit a real financial instruction. All accounts, orders, fills, balances and P/L remain virtual under SAF-001 through SAF-010. No GMO feed or other live price is used, stored or shown.

The module takes immutable input events and configuration and produces a replayable virtual ledger. Given identical ordered inputs and policy version, it must produce byte-for-byte-equivalent normalized ledger entries and balances. Wall-clock calls, ambient randomness, locale-sensitive formatting and implicit currency conversion are excluded.

## Account, amount and price representation

- The initial account denomination and settlement currency are JPY. Initial virtual cash is a non-negative `BigDecimal` constrained to whole yen. Realized losses are recorded in full and may make the cash balance negative. A negative balance is an accounting result, not ledger corruption; the ledger never clips losses, refuses settlement solely for insufficient simulated cash, or resets a negative balance to zero. No `Float` or `Double` is permitted in price, quantity, balance, P/L, fee or rounding calculations.
- Instrument prices use `BigDecimal` and the `priceIncrement` carried by the synthetic instrument. Quote identity includes synthetic source, scenario, seed, pair, session and event ordinal.
- Contract quantity is a positive whole number of base-currency units represented as `BigDecimal` with scale 0. Fractional units are rejected in the initial policy.
- JPY settlement rounding is the explicit versioned `HALF_UP` policy to whole yen. For one close-fill/settlement event, exact unrounded P/L across all FIFO allocations is summed first, then rounded once. Separate partial-close orders are separate settlement events and each rounds once; the resulting difference from one combined close is specified and covered by golden tests.
- This implementation supports only pairs quoted in JPY. Every non-JPY quote currency is explicitly rejected. No conversion route or fallback is implemented. Valuation that cannot be made from a current eligible JPY quote is `Unavailable`, never a numeric zero.

## Quote-side and spread rules

- Opening a long uses Ask; closing a long uses Bid.
- Opening a short uses Bid; closing a short uses Ask.
- Long quote-currency P/L is `(exit Bid - entry Ask) × closed quantity`.
- Short quote-currency P/L is `(entry Bid - exit Ask) × closed quantity`.
- Spread is already represented by entry/exit sides. The engine does not subtract a second spread charge. Phase 2A virtual fees and slippage are fixed at zero; no fee or slippage input is exposed.
- `acceptOrder()` and `onMarketEvent()` serialize on the same ledger monitor. Order acceptance captures the latest event ordinal in that operation; each quote fill re-evaluates the ledger-owned current feed state and quote freshness. A cached `QuoteReadiness` or caller-supplied snapshot is not accepted. The fill needs a later event ordinal, later monotonic receipt and a market timestamp at or after acceptance. Equal wall timestamps are valid only with that proven later event position.
- Gap, close, disconnect, reconnect/session change and stale/unavailable context block fills and cancel pending orders as specified by the reducer. The first fresh quote that recovers a gap establishes readiness but does not itself fill an order. Unknown event cursor, mismatched source/pair/session and stale/future prices fail closed.
- A quote that becomes stale while an order is waiting does not by itself cancel that order. The first later quote that independently passes all source, pair, session, ordering, clock, market and freshness checks is the fill candidate; the reducer does not skip it because the previously held quote was stale. Explicit Gap, disconnect, close and session change still cancel waiting orders.
- Every accepted order receives a unique increasing ledger-local acceptance ordinal. Orders eligible on the same quote are processed in that order, independent of order-ID spelling; FIFO lot order follows actual opening fill order.
- Non-quote market events are also checked against the evaluation wall clock, monotonic clock, prior event clock and active session before they can mutate state. A session ID cannot be reopened after it has been ended; delayed old-session `CONNECTING` events cannot restore it.

## Positions, FIFO and partial close

Each accepted virtual opening fill creates an immutable lot with its unique order/fill identity, side, instrument, original and remaining base quantity, entry-side price, quote currency, source/session/event position, scenario/policy versions and deterministic timestamp fields. No broker queue, liquidity or exact real-world execution behavior is implied.

A close request is virtual and may close up to the requested remaining position quantity. The allocator selects the oldest eligible open lots in FIFO order, closes only the amount requested, and emits one allocation per lot. Any remainder stays open. Opposite-side netting, reversal in one command, over-close, negative quantity and cross-instrument allocation are rejected. The fill model does not claim equivalence to an FX venue.

## Append-only deterministic ledger

Ledger writes are immutable, ordered events reduced into balances and positions. A settled close generates one realized-P/L posting after conversion/rounding policy is applied; the same spread or conversion cannot be posted twice. Every posting records currency, exact unrounded amount, rounded settlement amount, rounding rule version, source quote identity, order/lot/fill identity, before/after balance, policy version and deterministic event key.

The event key is unique within the virtual account and includes the source session/event ordinal plus deterministic allocation index. Replaying the same order or market-event key with the same payload produces no second balance mutation. A different payload under an existing key is an integrity failure and halts the simulation. Re-running the same ordered synthetic inputs and order commands must produce identical normalized entries and final balances; no mutable “balance only” shortcut is allowed.

Opening/closing virtual activity and realized/unrealized P/L remain separate ledger facts. Unrealized P/L is a derived view and is never posted as cash. A synchronized account valuation reports initial funds, balance, realized P/L, unrealized P/L and net assets from one state. With no open quantity, unrealized P/L is zero and net assets equal balance; with open quantity and no eligible mark, unrealized P/L and net assets are explicitly unavailable. An independent journal auditor reconstructs balances, realized P/L, orders and FIFO lots from entries and compares them to reducer state. No deposits, withdrawals, transfers, payments, external-account links, credential capture or real/virtual conversion exist.

## Deterministic synthetic input contract

Only `QuoteSource.Synthetic` is accepted. Inputs must specify seed, scenario, pair metadata, `priceIncrement`, initial state, ordered market/generation/receipt times, monotonic receipt values, session/event ordinals and explicit market/connection/gap events. A live provider adapter, raw network response or unidentified quote is rejected before the simulation engine.

No synthetic currency conversion is implemented in Phase 2A. Any future conversion support requires a separate design and explicit synthetic lineage; no lookup or fallback is permitted.

## Verification plan required before implementation acceptance

1. **Arithmetic:** JPY scale, exact increment alignment, long/short equations, explicit settlement rounding, large amount/precision boundaries, and proof there is no `Double`/`Float` path.
2. **Execution sides:** long opens at Ask/closes at Bid; short opens at Bid/closes at Ask; spread impact appears exactly once.
3. **FIFO and partial closes:** multiple lots, partial allocation across several lots, remainder preservation, exact zero-close behavior, over-close rejection and no cross-side/instrument allocation.
4. **Order-time proof:** event later than acceptance; same wall timestamp accepted only with later event ordinal and monotonic receive proof; unknown/equal/older cursor rejected; stale/future/closed/gap/disconnected input rejected.
5. **JPY boundary and valuation:** JPY quote settlement succeeds; non-JPY quote currency is rejected; unavailable mark-to-market remains an explicit unavailable result and never a numeric zero.
6. **Replay/integrity:** identical seed/input yields identical ledger and final position state; repeated order/event key does not double post; conflicting duplicate key halts; close allocations, settlement and balance commit atomically; audit independently replays and detects altered or missing ledger facts. Negative cash after a confirmed loss remains a valid accounted balance.
7. **Boundary/safety:** synthetic source only, read-only market feed contract, no network/credential/payment/broker order capabilities, no live quote fixture/log/artifact, SAF-001–SAF-010 scan and review.

## Stop conditions

The simulator halts new fills and leaves balances unchanged if input identity, timestamps, event ordering, source/session, pair, price increment, market/connection/gap state, synchronized execution cursor, rounding policy, ledger key or reducer integrity cannot be proven. It must not repair uncertainty through interpolation, current wall time, currency conversion guesses, rounding guesses or silently selected quote side. A failed ledger invariant is a blocking defect, not a recoverable warning.

## Deferred decisions

- Phase 2A merge approval remains pending a separate Owner decision after Draft PR review.
- JPY rounding and zero fee/slippage are frozen for this phase; changing them requires a new policy version and independent golden vectors.
- Non-JPY conversion is not implemented. Any later support requires a separate specification and explicit synthetic conversion stream.
- No leverage, margin, liquidation, swap, limit/stop order, UI or persistent storage behavior is implemented.
- No AI trading, live feed, production UI, always-on server, cloud service or paid dependency is in this design scope.
