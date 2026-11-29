# MarketLab Phase 0 — research and design

**Research snapshot:** 2026-11-29  
**Scope:** research, product/system design and a single-request, read-only public-data schema PoC. This document does not authorize Phase 1 or production feature implementation.

## 1. Decisions and boundaries

- MarketLab remains a virtual-only FX simulator. All cash, orders, fills, positions and P/L are simulated.
- The only market-data integration candidate in this phase is GMO Coin's unauthenticated FX Public API. Private APIs, API keys, credentials and order routes are out of scope.
- The PoC performs one HTTPS GET of the public ticker, validates response structure, prints no prices and stores no response. It does not establish a right to archive, display or redistribute live quotes.
- Preserve SAF-001 through SAF-010 from [AGENTS.md](../../AGENTS.md). No paid service or billing is proposed.
- Phase 1 is not authorized. Implementation of the designed app, quote persistence, ongoing polling, simulation UI and any trading engine requires a separate Owner decision.

## 2. GMO Coin FX public API and conditions

### 2.1 Public API facts

The official FX API reference identifies the public base URL as `https://forex-api.coin.z.com/public`; `GET /v1/ticker` needs no parameters and returns the latest prices for all symbols. Each row includes `symbol`, `ask`, `bid`, `timestamp` and `status`. Prices are decimal strings; `ask` is the buy quote, `bid` the sell quote. The API company page distinguishes the unauthenticated Public API from authenticated Private APIs. The November 2026 notice says Public API quote/order-book access continues while the revised agreement is pending. See [FX API reference](https://api.coin.z.com/fxdocs/), [FX API service page](https://coin.z.com/jp/corp/product/info/fx/api/) and [November 2026 API notice](https://coin.z.com/jp/news/2026/11/16747/).

The FX reference documents Public WebSocket as another option. Phase 0 does not open a WebSocket or poll continuously. Published limits and load-related caveats can change; check the current API documentation before any future integration. A single read request in this PoC is not a throughput or availability assessment.

### 2.2 Usage terms, rights and limits

The API documentation establishes how to access the endpoint, but the reviewed public materials did not establish an explicit license permitting MarketLab to retain, display or redistribute quote data. The FX agreement and pre-contract disclosure are linked from GMO Coin's [terms and disclosures page](https://coin.z.com/jp/corp/policy/terms/); those disclosures govern the financial product and do not by themselves establish a data redistribution license. Before quote history, screenshots with live prices, public datasets or user-facing quote display are designed, the Owner should obtain and record GMO Coin's applicable written data-use/redistribution terms or confirmation. Until then: no quote value in source, repository, CI log, artifact, committed fixture or telemetry; no public retention or redistribution. This is the conservative project interpretation under SAF-010, not a legal conclusion.

The API call being free and unauthenticated is not treated as permission for a commercial or public data use. GMO states that FX quote/account reads are free on its FX API page. Public and Private are different API scopes; only the Public read endpoint is in this project scope.

### 2.3 FX product rules to model (reference only)

The current FX product page lists 21 pairs, including USD/JPY and cross pairs; quote steps are 0.001 for JPY pairs and 0.00001 for non-JPY pairs. Published trading hours are Monday 07:00 through Saturday 05:59 Japan time, with holiday/year-end variation; order acceptance is 24/365 except maintenance. The page lists API new-order minimums of 100 units for standard pairs and 10,000 for TRY/JPY, ZAR/JPY, MXN/JPY, HUF/JPY, SEK/JPY and NOK/SEK. Its published product terms list maximum leverage and initial margin rules; these are broker-specific terms, not a recommendation or MarketLab target. GMO's [2025 rule notice](https://coin.z.com/jp/news/2025/09/15045/) changed three exotic-pair API minimums to 10,000, showing that values must be versioned and rechecked rather than hard-coded as universal FX facts. See [current FX product rules](https://coin.z.com/jp/corp/product/info/fx/).

The product is leveraged OTC FX, not delivery of currency. GMO describes daily swap points and notes that charges/credits depend on position direction; its exact schedule and calculation must be versioned if ever simulated. The current API terms also describe an API execution fee of 0.002% of converted execution value, while displayed product trading commission is free. The simulator must not conflate those differing service/route terms. No real-account behavior is modeled by default.

## 3. Market-data retrieval PoC

Run `python3 scripts/phase0/gmo_fx_public_poc.py` once from a network-enabled environment. It performs one GET with a 15-second timeout, validates HTTP/API success, finds exactly one USD_JPY row, checks decimal-string bid/ask and metadata, then reports only structural booleans and API status. It does not print bid/ask, raw JSON, or timestamps and writes no files. This proves endpoint reachability and schema only at the time of this run; it is not a feed reliability, latency, continuity, licensing or production-readiness test.

**Recorded run (2026-11-29):** `request=ok`, HTTP 200, API status 0, 21 ticker rows, exactly one USD_JPY row, bid/ask decimal strings and timestamp present. The API-reported market status was `CLOSE` (the request was made on Sunday Japan time). Quote values were withheld and no payload was persisted. This verifies schema/reachability only; closed-market status is not evidence of a live feed.

## 4. Virtual fill engine design

This section is a proposed deterministic simulation contract, not an implementation or a claim of exchange-equivalent execution.

- Inputs are immutable quote snapshots with source, pair, bid, ask, source timestamp, receive timestamp, and explicit stale/market-closed flags. Preserve both source and device time; never silently substitute one for the other.
- Long opens buy at ask and long closes sell at bid. Short opens sell at bid and short closes buy at ask. Spread is therefore included once in fills; do not subtract it again as a separate P/L cost.
- Market orders use the first eligible fresh snapshot after submission. If the quote is stale, crossed, missing, market-closed, out of order, or too old under the configured freshness limit, reject/mark unavailable rather than inventing a fill.
- Limit orders fill only when a later eligible bid/ask reaches the limit according to side. Stop orders trigger on the configured side and then use the virtual market fill rule; gap-through behavior uses the next available executable quote, with adverse slippage applied if enabled.
- Partial fills, queue priority, liquidity and real broker matching are not claimed. The MVP proposal uses all-or-nothing fills at one eligible quote. This should be visible as a simulator simplification.
- Slippage is an explicit, deterministic scenario parameter in ticks, default zero for baseline educational scenarios; never randomized without a recorded seed and user-visible disclosure.
- If candle-only historical data cannot resolve intrabar order (stop/target both touched), use adverse ordering or mark ambiguous; never choose the favorable path. Historical candle data must be separately licensed.
- Every order/fill records the simulation rule version, quote identifier, timestamps and assumptions so an outcome can be replayed.

## 5. Financial calculation specification

- Use decimal/fixed-point values for prices, quantity and money; do not use binary floating point for ledger calculations. Retain source precision, then apply explicitly named rounding rules at documented boundaries.
- Represent a pair as base/quote. Quantity is in base units; a quote delta converts to quote currency. Convert quote currency to account currency using an explicit conversion quote and side; if unavailable or stale, expose P/L as unavailable rather than silently using mid or a prior value.
- For a long, mark-to-market uses current bid against open ask; for a short, current ask against open bid. Realized P/L is based on the closing executable side, less explicitly modeled charges. Track spread, slippage, swap and commission separately for audit, without double counting.
- Define equity = virtual balance + unrealized P/L + accrued virtual swap; define used margin and free margin only for the optional educational margin model. Label any broker-like maintenance/margin threshold as a simulation parameter, not financial advice or a real GMO account calculation.
- Specify close allocation (FIFO for MVP proposal), partial-close pro-rata allocation, sign behavior, negative values and rounding order. Store unrounded calculation inputs and rounded ledger output for deterministic replay.
- Do not infer tax treatment, promise profitability or present values as advice. Broker official P/L and rounding rules are reference material only; MarketLab's simulation must state where it intentionally differs.

## 6. Android architecture proposal

Use a small layered Kotlin app aligned with Android's official architecture guidance ([Guide to app architecture](https://developer.android.com/topic/architecture)):

```text
Compose UI → ViewModel / screen state → domain use cases → core simulation
                                    ↘ repositories → public read-only data source
                                                ↘ local storage (only after rights decision)
```

- `:app` owns Compose screens, navigation, lifecycle-aware ViewModels, permissions and Android-specific adapters.
- `:core` remains a pure Kotlin/JVM domain boundary for quote value objects, deterministic calculations, order/fill simulation, validation and clocks. Keep networking and Android APIs out of `:core`.
- A data source interface separates fake/replay data from the future public API adapter. A repository exposes freshness and availability state, not only a number.
- A persistence adapter is not part of MVP until data retention rights and retention period are established. Virtual account persistence can be local and user-controlled, isolated from market data storage.
- Inject time, quote source and simulation rule version to make results reproducible. UI renders stale/closed/unavailable states and keeps the virtual-only label prominent.
- No authentication module, financial credential storage, private API client, payment SDK or order submission adapter.

## 7. Always-on monitoring and Android background behavior

“Always on” is a product requirement to validate, not a promise that an Android app can run indefinitely. Android recommends choosing task APIs by work type; WorkManager suits deferrable periodic work, while a long-running, user-noticeable task may require a foreground service and its persistent notification. Current Android rules limit when a foreground service can start from the background and require declared service types/permissions on newer targets. See [background task overview](https://developer.android.com/develop/background-work/background-tasks), [services overview](https://developer.android.com/develop/background-work/services) and [foreground service launch rules](https://developer.android.com/develop/background-work/services/fgs/launch).

Proposal: while the app is foregrounded, use a single public read-only stream if GMO's current public WebSocket limits permit. For an explicit user-started background monitoring session, first validate current Android foreground-service eligibility, type, notification, battery policy, reconnect/backoff and stop controls. Never silently restart at boot or claim guaranteed 24/7 operation. WorkManager may refresh non-urgent state at platform-scheduled intervals, not provide tick monitoring. If reliable 24/7 server-side monitoring is later required, compare self-hosted operation and approved no-cost options; no paid service is authorized.

## 8. Structural safety design

- Keep a compile-time module boundary: data client interface exposes only public quote/status types; it has no credential parameters and no generic arbitrary URL method.
- Pin/allowlist the GMO public host and GET routes. Reject redirects to other hosts. Do not include Private API host/path constants, HMAC code, API key fields, secret storage, brokerage login, order endpoints, deposit/withdrawal/transfer/payment code.
- Simulator commands only mutate an isolated virtual ledger. There is no “live” enum/flag or mode switch, no real-cash balance source and no output capable of becoming a broker order.
- Keep `仮想取引専用 · 実資金は使用しません` visible in core app surfaces. Network state and data source should be identified as public market data; simulated fills must be labeled as virtual.
- CI/source review should reject secret-like credentials and forbidden private/order endpoints; test that no network adapter accepts or dispatches orders. Review permissions and dependency additions before implementation.
- SAF-010 controls quote fixtures/logging. Until rights are verified, CI must not dump responses, screenshots, XML attachments or debug logs containing live quotes.
- No paid cloud, market data subscription, proxy, brokerage integration or external execution service without explicit Owner approval.

## 9. MVP specification proposal

**In scope for a future Owner-approved implementation:**

1. Virtual-only onboarding with initial simulated balance and persistent safety notice.
2. A small watchlist showing pair, bid/ask, spread, source time and stale/closed state after data rights are resolved; otherwise use synthetic fixtures.
3. Manual virtual market/limit/stop orders, positions, close action, virtual balance/equity and a replayable activity ledger.
4. Clear simulated execution assumptions, source attribution, update time, educational-only warning and no profitability claims.
5. Local settings for watchlist, display and simulation assumptions; reset/export virtual ledger with explicit confirmation.
6. Basic accessible Japanese UI; offline state and deterministic demo scenario.

**Out of scope:** real orders, real account linking, broker credentials, deposits/withdrawals/transfers/payments, copy trading, remote execution, AI live trading, user-to-user funds, paid services, monetization and public quote history before rights clearance.

## 10. Formal roadmap and phase gates

| Phase | Purpose | Deliverable | Gate |
| --- | --- | --- | --- |
| 0 | Research and design | This research/design package, one-shot public endpoint schema proof, rights/operations questions | Owner reviews data rights, MVP, math contract and monitoring model |
| 1 | Product implementation | Not authorized in this task | Requires explicit Owner approval; scope and SAF review first |
| 2 | Simulation validation | Deterministic calculation cases, replay, adverse/ambiguous fill cases, safety review | No release until calculation and safety evidence accepted |
| 3 | Operational readiness | Android lifecycle/battery/network validation, accessibility, release and support plan | Owner acceptance; no 24/7 guarantee absent proof |
| 4 | Release decision | Signed-off virtual-only build and disclosures | Separate explicit release approval |

Phase 0 has no production service-level objective. Milestones for later phases should be estimated after the Owner chooses the data rights and monitoring approach.

## 11. Open questions for Owner review

1. Obtain written confirmation of quote display, caching, retention and redistribution permissions before integrating live quotes.
2. Decide whether Phase 1 should begin with synthetic/replay data or gated GMO public data.
3. Select the simulator convention (all-or-nothing, one quote per fill, freshness threshold, slippage scenarios, FIFO close allocation) and review its educational disclosures.
4. Define what “always monitoring” means on Android and accept its foreground notification, user controls, battery and platform limitations.
5. Decide local ledger export/reset expectations and whether any historical quote data is permitted.
6. Approve Phase 1 scope only after reviewing this Draft PR; this Phase 0 work does not grant that approval.

## Sources checked 2026-11-29

- [GMO Coin FX Public API reference](https://api.coin.z.com/fxdocs/) — Public ticker endpoint/schema and public WebSocket reference.
- [GMO Coin FX product information and current rules](https://coin.z.com/jp/corp/product/info/fx/) — pairs, tick sizes, hours, API order minimums and product conditions.
- [GMO Coin FX API service information](https://coin.z.com/jp/corp/product/info/fx/api/) — Public/Private distinction and published fees.
- [GMO Coin FX API minimum quantity change, 2025-09](https://coin.z.com/jp/news/2025/09/15045/) — exception pairs changed to 10,000 units.
- [GMO Coin API agreement notice, 2026-11](https://coin.z.com/jp/news/2026/11/16747/) — Public reads remain available while updated agreement is pending.
- [GMO Coin terms and disclosure index](https://coin.z.com/jp/corp/policy/terms/) — FX contract/pre-contract document links; no data redistribution license was located in the reviewed public pages.
- [Android app architecture](https://developer.android.com/topic/architecture).
- [Android background tasks](https://developer.android.com/develop/background-work/background-tasks), [services](https://developer.android.com/develop/background-work/services), [foreground service launch rules](https://developer.android.com/develop/background-work/services/fgs/launch).
