# Phase 2A: Synthetic-only virtual execution and JPY ledger design

**Status:** specification only. This document does not authorize implementation. Phase 2A code waits until PR #3 integration has been reviewed and a separate implementation instruction is given.

## Scope and hard boundary

Phase 2A is a pure Kotlin/JVM deterministic simulation core. It consumes only explicitly identified synthetic market data, has no Android dependency, network client, persistence backend, broker integration or order endpoint, and cannot emit a real financial instruction. All accounts, orders, fills, balances and P/L remain virtual under SAF-001 through SAF-010. No GMO feed or other live price is used, stored or shown.

The module takes immutable input events and configuration and produces a replayable virtual ledger. Given identical ordered inputs and policy version, it must produce byte-for-byte-equivalent normalized ledger entries and balances. Wall-clock calls, ambient randomness, locale-sensitive formatting and implicit currency conversion are excluded.

## Account, amount and price representation

- The initial account denomination and settlement currency are JPY. The virtual cash balance is a `BigDecimal` constrained to scale 0 at the ledger boundary. No `Float` or `Double` is permitted in price, quantity, balance, P/L, fee, conversion or rounding calculations.
- Instrument prices use `BigDecimal` and the `priceIncrement` carried by the synthetic instrument. Quote identity includes synthetic source, scenario, seed, pair, session and event ordinal.
- Contract quantity is a positive whole number of base-currency units represented as `BigDecimal` with scale 0. Fractional units are rejected in the initial policy.
- JPY settlement rounding is an explicit versioned policy. Proposed initial behavior is `HALF_UP` to whole yen, applied once when a settled amount enters the JPY ledger. Intermediate price differences and quote-currency P/L retain exact decimal precision. Any alternative policy requires an explicit spec revision and golden test vectors.
- A pair with JPY as quote currency can compute JPY P/L directly. A non-JPY quote currency requires an explicit, fresh, synthetic conversion path to JPY with its own source/session/time proof. When that conversion is absent or ineligible, conversion is unavailable: no guessed, last-known, online or market-mid substitute may be used. The JPY settled balance remains unchanged and the operation is rejected or retained in a clearly separate unconverted diagnostic state; it is never silently recorded as JPY.

## Quote-side and spread rules

- Opening a long uses Ask; closing a long uses Bid.
- Opening a short uses Bid; closing a short uses Ask.
- Long quote-currency P/L is `(exit Bid - entry Ask) × closed quantity`.
- Short quote-currency P/L is `(entry Bid - exit Ask) × closed quantity`.
- Spread is already represented by entry/exit sides. The engine must not subtract a second spread charge. Any explicit fee or slippage is a separate named synthetic policy input and ledger entry.
- A fill candidate passes the Phase 1A-R1 current-snapshot and accepted-event-position contract on every fill tranche. Its market, generation and receive event must be proven after acceptance. Cached readiness, stale prices, future prices, closed market state, gaps, stale context, unknown order cursor, mismatched source/pair/session and unconverted P/L all stop the fill.

## Positions, FIFO and partial close

Each accepted virtual opening fill creates an immutable lot with its unique order/fill identity, side, instrument, original and remaining base quantity, entry-side price, quote currency, source/session/event position, scenario/policy versions and deterministic timestamp fields. No broker queue, liquidity or exact real-world execution behavior is implied.

A close request is virtual and may close up to the requested remaining position quantity. The allocator selects the oldest eligible open lots in FIFO order, closes only the amount requested, and emits one allocation per lot. Any remainder stays open. Opposite-side netting, reversal in one command, over-close, negative quantity and cross-instrument allocation are rejected. The fill model does not claim equivalence to an FX venue.

## Append-only deterministic ledger

Ledger writes are immutable, ordered events reduced into balances and positions. A settled close generates one realized-P/L posting after conversion/rounding policy is applied; the same spread or conversion cannot be posted twice. Every posting records currency, exact unrounded amount, rounded settlement amount, rounding rule version, source quote identity, order/lot/fill identity, before/after balance, policy version and deterministic event key.

The event key is unique within the virtual account and includes the source session/event ordinal plus deterministic allocation index. Replaying a previously accepted key is idempotent and produces no second balance mutation. A different payload under an existing key is an integrity failure and halts the simulation. Replay verifies that recomputed balance and position state exactly matches recorded reduction output; no mutable “balance only” shortcut is allowed.

Opening/closing virtual activity and realized/unrealized P/L remain separate ledger facts. Unrealized P/L is a derived view and is never posted as cash. No deposits, withdrawals, transfers, payments, external-account links, credential capture or real/virtual conversion exist.

## Deterministic synthetic input contract

Only `QuoteSource.Synthetic` is accepted. Inputs must specify seed, scenario, pair metadata, `priceIncrement`, initial state, ordered market/generation/receipt times, monotonic receipt values, session/event ordinals and explicit market/connection/gap events. A live provider adapter, raw network response or unidentified quote is rejected before the simulation engine.

Synthetic conversion quotes, when a future test case needs them, must be explicit generated inputs with their own seed and source lineage. They must meet the same freshness, ordering, session and post-order acceptance rules as the primary quote. No lookup or fallback is allowed when conversion data is missing.

## Verification plan required before implementation acceptance

1. **Arithmetic:** JPY scale, exact increment alignment, long/short equations, explicit settlement rounding, large amount/precision boundaries, and proof there is no `Double`/`Float` path.
2. **Execution sides:** long opens at Ask/closes at Bid; short opens at Bid/closes at Ask; spread impact appears exactly once.
3. **FIFO and partial closes:** multiple lots, partial allocation across several lots, remainder preservation, exact zero-close behavior, over-close rejection and no cross-side/instrument allocation.
4. **Order-time proof:** event later than acceptance; same wall timestamp accepted only with later event ordinal and monotonic receive proof; unknown/equal/older cursor rejected; stale/future/closed/gap/disconnected input rejected.
5. **JPY conversion:** direct JPY quote settlement, explicit synthetic conversion, missing conversion rejected without balance mutation, stale/future/mismatched conversion rejected.
6. **Replay/integrity:** identical seed/input yields identical ledger and final position state; repeated event key does not double post; conflicting duplicate key halts; different event order changes only according to the documented deterministic reducer.
7. **Boundary/safety:** synthetic source only, read-only market feed contract, no network/credential/payment/broker order capabilities, no live quote fixture/log/artifact, SAF-001–SAF-010 scan and review.

## Stop conditions

The simulator halts new fills and leaves balances unchanged if input identity, timestamps, event ordering, source/session, pair, price increment, market/connection/gap state, execution context revision, rounding policy, conversion quote, ledger key or reducer integrity cannot be proven. It must not repair uncertainty through interpolation, current wall time, last-known currency conversion, rounding guesses or silently selected quote side. A failed ledger invariant is a blocking defect, not a recoverable warning.

## Deferred decisions

- Phase 2A implementation and merge approval remain pending a separate instruction after PR #3 integration review.
- JPY rounding policy and any explicit virtual fee/slippage scenarios require owner/product review before being frozen.
- Non-JPY conversion support may be omitted from the first implementation entirely; if included later, only explicit synthetic conversion streams are permitted.
- No AI trading, live feed, production UI, always-on server, cloud service or paid dependency is in this design scope.
