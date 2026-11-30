# Phase 2B-1: Synthetic Virtual Order Engine

**Status:** Implementation is authorized on `feature/phase-2b1-order-engine` after PR #4 integration and main SHA/tree/Required CI confirmation. Delivery is a separate Draft PR; its merge is not approved.

## Scope and boundaries

Implement an in-memory, deterministic, pure Kotlin/JVM extension of the virtual JPY ledger. It accepts only `QuoteSource.Synthetic`, positive whole base-unit quantities, and eligible synthetic quotes. Orders never leave the process as financial instructions. No Android UI, storage, network, broker, credentials, live data, conversion, leverage, margin, liquidation, swap, server or AI execution is included. SAF-001 through SAF-010 remain binding.

The engine covers market, LIMIT and STOP orders for virtual opens and closes; cancellation and explicit simulated-time expiry are included. STOP-LIMIT, OCO, IFD and trailing stops are excluded. All accepted orders get an increasing acceptance ordinal. Each market event and user command is serialized by one engine monitor and committed atomically with its journal entries. Event order, not string IDs or thread scheduling, decides cancel/fill races.

## Order request model

Separate four concepts in the request: action (`OPEN`/`CLOSE`), position side (`LONG`/`SHORT`), order kind (`MARKET`/`LIMIT`/`STOP`), and an optional positive price aligned to the instrument increment. MARKET has no trigger/limit price. LIMIT and STOP require one. Request validation rejects extra or missing price fields. The quote side is derived from action and position side:

| Position action | Open | Close |
|---|---|---|
| LONG | Ask | Bid |
| SHORT | Bid | Ask |

## Deterministic market order rules

- MARKET fills at the first eligible post-acceptance quote using the derived execution side.
- Buy LIMIT (LONG open or SHORT close) becomes executable when Ask `<= limit`; sell LIMIT (SHORT open or LONG close) when Bid `>= limit`. The simulated fill uses that eligible quote-side price, which must not be worse than the limit. Price improvement is an initial synthetic model choice, not a claim about venue execution.
- Buy STOP (LONG open or SHORT close) triggers when Ask `>= stop`; sell STOP (SHORT open or LONG close) when Bid `<= stop`. The trigger price and trigger quote/event are journaled separately from the fill price. The initial model fills as a virtual market order at the same eligible quote-side price that triggered it. A gap through the trigger fills at the observed synthetic quote price, never at the stop price by interpolation.
- No gap interpolation or inferred prices are allowed. A quote must pass the Phase 2A source, pair, session, state, freshness and sequence contract. Stale marks alone keep an accepted waiting order pending, but an explicit Gap, market close, disconnect, stop, session change or invalid stream state cancels pending orders under the conservative Phase 2A policy.
- All prices use `BigDecimal`; quantities are positive whole base units. JPY settlement and Phase 2A FIFO rounding continue unchanged: sum exact lot P/L then round once per close fill with versioned `HALF_UP`. Fees and slippage remain fixed at zero.

## State machine and commands

Allowed states are `ACCEPTED`, `WORKING`, `TRIGGERED`, `FILLED`, `CANCELLED`, `EXPIRED` and `REJECTED`.

- A MARKET request goes `ACCEPTED` then `FILLED` on its first eligible later quote; it is `REJECTED` if acceptance preconditions fail.
- LIMIT and STOP go `ACCEPTED` then `WORKING`. STOP goes through `TRIGGERED` and `FILLED` only on the same eligible event under the initial all-at-once policy. The journal preserves both transitions and trigger facts.
- `cancel(orderId, commandId, virtualAt, eventCursor)` is serialized with quotes and expiry. If the cancel command is ordered first, the order is `CANCELLED` and later quotes cannot fill it. If the eligible quote is processed first, it is `FILLED` and cancellation is rejected without a second journal mutation. Repeated identical command ID/payload is idempotent; reusing an ID with different contents is an integrity error.
- Optional expiry is an explicit virtual `Instant` attached at acceptance. `advanceVirtualTime(commandId, virtualAt, eventCursor)` is a serialized deterministic command; it expires due pending orders in acceptance-ordinal order and records the command plus each expiry. A market event may also advance virtual time when its eligible event time is later. No wall-clock timer or Android background task is used. Event ordinal breaks equal-time ties consistently. Expired orders cannot later trigger.
- At an exact expiry timestamp, expiry is processed before a quote trigger/fill. A cancel command carries the current source event cursor; a stale cursor is rejected. Cancel/quote/expiry calls share the ledger monitor, so recorded command/event order fixes the race. Identical command ID and payload is idempotent; changing payload under an existing command ID is an integrity failure.
- Illegal transitions, repeated fills, fills after cancel/expiry, duplicate transition IDs, reused command IDs with different payloads, or journal/account invariant failures stop affected processing and are surfaced explicitly.

## Closing quantity and accounting

Close orders are accepted only when current open quantity covers their requested whole quantity. Several waiting close orders may each pass the initial check, so every candidate fill rechecks the then-current remaining quantity in acceptance order. If remaining quantity is insufficient, reject the full order with a reason; never silently shrink, over-close, or create an unintended reverse position. FIFO allocations follow opening fill order and are committed atomically with order state, cash and journal records. Confirmed losses can make virtual cash negative; this remains an accounted result, not a reason to omit a fill.

## Append-only journal and replay

Journal facts include accepted request, acceptance ordinal, expiry, virtual-time advance, order-state transition, trigger price/quote/event, fill price/quote/event, cancellation/expiry/rejection reason, FIFO allocations, settlement, before/after cash, rounding-rule version and deterministic event/command IDs. The implementation extends the Phase 2A `VirtualLedger` reducer and auditor rather than adding a second account or settlement path. Replaying the same ordered synthetic events and commands yields the same normalized journal. Duplicate same-payload input is idempotent; same key/different payload is an integrity failure. The independent Phase 2A auditor reconstructs order state and verifies trigger/fill relation, balances, positions, FIFO allocations, event uniqueness and chronology without reading live derived state.

## Verification matrix

1. LIMIT buy/sell not reached, exact threshold, crossed threshold and worse-than-limit rejection; first eligible quote; both position/action combinations use correct side.
2. STOP buy/sell not triggered, exact threshold, gap-through, correct observed fill, separate trigger/fill records, spread widening, and ineligible quote rejection.
3. Acceptance causality and same-timestamp ordinal order; deterministic order acceptance, market event, cancel, expiry and quote races; repeated IDs, conflicting IDs, duplicate trigger and duplicate fill.
4. Expiry just before/at/after a virtual event; no wall-clock waiting; cancelled/expired order cannot revive.
5. Market close, explicit Gap, disconnect, session switch, stale/future/unknown time, sequence reversal and invalid price all prevent fills and apply stated cancel policy.
6. Multiple simultaneous close orders: enough quantity, exact exhaustion, insufficient quantity, full-order rejection, and no accidental reverse position.
7. FIFO, partial close, exact positive/negative P/L, positive and negative half-yen `HALF_UP`, independent golden vectors, negative cash, account valuation and journal reconstruction.
8. Identical replay, synthetic-only boundary, source/session/pair consistency, atomic state/journal changes on injected failures, and SAF-001 through SAF-010 review.
9. Cloud offline clean build, JVM tests, Debug build, Lint; Required CI 4/4; Android Formal API 26 and 36. All evidence must identify one final HEAD.

## Explicit exclusions and stop conditions

No live feed or market storage/display/P&L, external inquiry, Room/persistent recovery, non-JPY conversion, margin/leverage/liquidation/swap, production UI, always-on processing, server, AI trading, real-money feature, paid service or Phase 2B-2. Stop for an unresolved order/quote causal race, inability to make fill and ledger commit atomic, an auditor mismatch, a financial golden-vector mismatch, safety-boundary regression, or a required design/policy decision outside the approved scope. Passing Phase 2B-1 verification permits only a Draft PR submission and Owner review.
