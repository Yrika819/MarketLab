# MarketLab Phase 0 — research and design

**Research snapshot:** 2026-11-29  
**Scope:** research, product/system design and a single-request, read-only public-data schema PoC. The Owner separately authorized Phase 1A common-core work. This document does not authorize live-feed integration, real market price retention, or production feature implementation.

## 1. Decisions and boundaries

- MarketLab remains a virtual-only FX simulator. All cash, orders, fills, positions and P/L are simulated.
- The only market-data integration candidate in this phase is GMO Coin's unauthenticated FX Public API. Private APIs, API keys, credentials and order routes are out of scope.
- The PoC performs one HTTPS GET of the public ticker, validates response structure, prints no prices and stores no response. It does not establish a right to archive, display or redistribute live quotes.
- Preserve SAF-001 through SAF-010 from [AGENTS.md](../../AGENTS.md). No paid service or billing is proposed.
- Phase 1A is authorized only for the provider-independent synthetic common core. Phase 1B live-feed use, live-price persistence/display, ongoing polling and market-data-backed virtual execution require separate Owner approval and data-rights clearance.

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
- `:core` remains a pure Kotlin/JVM domain boundary for quote value objects, deterministic calculations, order/fill simulation, validation and clocks. Keep networking and Android APIs out of `:core`; a read-only market source exposes only a Kotlin `Flow<MarketDataEvent>` (connection, market, availability, gap and quote events) plus explicit suspend `start()` and `stop()` lifecycle calls.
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
6. Phase 1A has separate Owner approval; Phase 1B and later phases remain unapproved and require their own review.

## Sources checked 2026-11-29

- [GMO Coin FX Public API reference](https://api.coin.z.com/fxdocs/) — Public ticker endpoint/schema and public WebSocket reference.
- [GMO Coin FX product information and current rules](https://coin.z.com/jp/corp/product/info/fx/) — pairs, tick sizes, hours, API order minimums and product conditions.
- [GMO Coin FX API service information](https://coin.z.com/jp/corp/product/info/fx/api/) — Public/Private distinction and published fees.
- [GMO Coin FX API minimum quantity change, 2025-09](https://coin.z.com/jp/news/2025/09/15045/) — exception pairs changed to 10,000 units.
- [GMO Coin API agreement notice, 2026-11](https://coin.z.com/jp/news/2026/11/16747/) — Public reads remain available while updated agreement is pending.
- [GMO Coin terms and disclosure index](https://coin.z.com/jp/corp/policy/terms/) — FX contract/pre-contract document links; no data redistribution license was located in the reviewed public pages.
- [Android app architecture](https://developer.android.com/topic/architecture).
- [Android background tasks](https://developer.android.com/develop/background-work/background-tasks), [services](https://developer.android.com/develop/background-work/services), [foreground service launch rules](https://developer.android.com/develop/background-work/services/fgs/launch).

## 12. P0-R1 formal common market-data contract

This is the MarketLab provider-independent contract. Provider adapters translate external data into it; no GMO field name or endpoint belongs in the common domain module.

### 12.1 Identity, pair and prices

- `QuoteSource` is an explicit identity (`Synthetic(seed, scenarioId)` or a named public provider adapter). Source identity is mandatory on quotes, candles and diagnostics. Synthetic data must always be labeled synthetic and must not masquerade as broker data.
- `CurrencyPair` is an immutable base/quote pair of three-letter uppercase ISO 4217 currency codes. Parsing validates exactly two recognized codes and rejects equal base/quote currencies. Pair metadata is a separate explicit catalog; arbitrary strings cannot silently create an instrument. Price increment is supplied per source/instrument and precision is never inferred by converting through `Double`.
- Bid and ask use `BigDecimal`, parsed directly from source decimal text, with a `priceIncrement` carried alongside them. Both must be positive and exact multiples of that increment. A quote with `bid > ask` is invalid and rejected. `bid == ask` is permitted only if the source provides it; synthetic scenarios may deliberately emit zero spread and label it.
- Common types do not encode GMO order sizes, account leverage or broker margin rules. Those are provider/product facts and are not part of the generic quote contract.

### 12.2 Time, freshness and availability

- `MarketQuote.marketTime` is the source's event/quote time, `generatedAt` is source generation time, and `receivedAt` is local wall-clock receipt time; local monotonic receipt time is stored separately. Market age, generation-to-receipt delay, and age since receipt are assessed independently. Never substitute another timestamp for an unknown market or generation time.
- A market or generation timestamp later than receipt, a wall-clock observation before receipt or regressing against its captured snapshot, or a regressing monotonic observation fails closed. Equal market and receive wall instants are allowed only as timestamps; later execution still requires a later event ordinal and monotonic receipt proof.
- Default freshness policy for the initial synthetic/adapter contract: age `0..5s` is `FRESH`; age `>5..30s` is `STALE`; age `>30s` is `UNAVAILABLE`. These are MarketLab policy defaults, not GMO guarantees. A future provider can supply a different explicitly versioned policy, but cannot weaken the no-old/no-future execution gate. `QuoteAvailability` combines freshness, market state, connection state and gap state into distinct `NO_DATA`, `AVAILABLE`, `STALE`, `MARKET_CLOSED`, `DISCONNECTED`, `DATA_UNAVAILABLE` and `INVALID` outcomes.
- `MarketStatus` (`OPEN`, `CLOSED`, `UNKNOWN`) is independent from `ConnectionState`. A closed market can still have an open transport and a last quote; it cannot produce an executable quote. `ConnectionState` distinguishes `STOPPED`, `CONNECTING`, `CONNECTED_NO_DATA`, `CONNECTED`, and `DISCONNECTED`.
- Quote unavailability reasons are explicit: `NO_DATA`, `STALE`, `MARKET_CLOSED`, `DISCONNECTED`, `INVALID`, or `GAP`. UI may show the last quote as historical context only with its age/status; execution consumers receive no eligible quote.

### 12.3 Sequence, gaps and reconnection

- Every source event is validated before publication. `QuoteSequenceGuard` scopes state by source/pair and explicit session, compares decimal prices numerically (`BigDecimal.compareTo`), and rejects scale-equivalent duplicates. Strictly older market time, non-advancing local event ordinal/monotonic receipt, or invalid provider sequence is rejected. A changed quote at the same market timestamp is accepted only when provider sequence and later local event/receipt order prove the order; otherwise it is ambiguous. Local event ordinals remain monotonic across sessions; provider sequence may reset only at an explicit session boundary.
- A missing expected update creates a gap. The stream emits a gap/availability state; consumers do not interpolate prices or candles. No eligible quote exists until a fresh valid update arrives after the gap.
- State flow: `STOPPED → CONNECTING → CONNECTED_NO_DATA → CONNECTED`; `CONNECTED` can publish `FRESH`, then degrade to `STALE` and `UNAVAILABLE` as age crosses policy thresholds. Transport loss moves to `DISCONNECTED` while preserving the previous quote only as stale context. Reconnection returns to `CONNECTED_NO_DATA`; it must receive and validate a fresh quote before returning to `CONNECTED`/executable state. Stop from any state cancels the source and ends in `STOPPED`.
- A future virtual order may fill only from a newly captured, current `MarketDataSnapshot` and valid `FRESH`, `OPEN`, post-acceptance quote with later local event ordinal and monotonic receipt, matching source/pair/session, connected state, and no gap. Cached `QuoteReadiness` is display-only and cannot authorize fills. Old snapshots, future/unknown times, missing quotes, disconnection, closed/unknown market state and invalid values all block fills. Price selection is ask for buy and bid for sell. This policy does not claim an exact match to any FX provider's execution.

### 12.4 Provider-specific facts versus common policy

| Topic | GMO FX documented fact | MarketLab common policy |
| --- | --- | --- |
| REST access | Public base `https://forex-api.coin.z.com/public`; `GET /v1/ticker`; no auth; all symbols in response | Future adapter may only use the fixed allowlisted public GET endpoint; not part of Phase 1A |
| Values | `ask`/`bid` are decimal strings; row has symbol, timestamp and OPEN/CLOSE status | Parse decimal exactly; carry market time and receive time separately; reject invalid/crossed prices |
| WebSocket | Public stream endpoint exists; subscribe/unsubscribe limited to one request per second per IP; load controls can apply | No continuous connection in 1A; future rate-limit/backoff policy must obey current docs |
| REST rate | Reviewed docs do not state a fixed public REST rate limit | Do not infer unlimited use; use low request rates and seek clarification before polling |
| Personal use/display/cache/P&L | Reviewed official materials do not clearly grant these separate uses | Unconfirmed until written terms/confirmation; no real quotes in repo/log/artifact |
| Redistribution | Reviewed materials do not establish third-party redistribution permission | Prohibited by project policy until rights verified |
| Public source code | API schema and endpoint are publicly documented; no source-publication-specific restriction was located in reviewed docs | Original adapter/client code may be public without quote payloads, subject to repository license and future terms review |

### 12.5 GMO usage-rights review and inquiry draft

The official API guide confirms that Public API access does not require authentication and documents quote retrieval; this establishes endpoint access, not a license for every downstream use. The official FX API page says rate/account retrieval is free. The reviewed official FX terms/disclosures and API notices did not answer whether an individual may persist prices locally, display them on a device, use them in virtual P/L calculations, or redistribute them. Do not infer permission from a free endpoint or personal/non-commercial use. The November 2026 notice concerns agreement acceptance for API operation; its statement that Public API remains available is not a data license.

| Use | Evidence found | Decision |
| --- | --- | --- |
| Individual direct Public API access | Unauthenticated Public API explicitly documented | Endpoint access is documented; usage remains subject to current terms and limits |
| On-device display | No explicit permission or prohibition found in reviewed official material | Unconfirmed; do not enable with live data yet |
| On-device historical price retention | No explicit permission or retention period found | Unconfirmed; do not persist live prices |
| Use in virtual P/L calculation | No explicit permission found | Unconfirmed; do not base product simulation on live GMO prices yet |
| Public WebSocket consumption | Endpoint and 1 subscribe/unsubscribe per second/IP limit documented | Technical access is documented; allowed purpose/retention remains unconfirmed |
| Redistribution to other users | No express redistribution right found | Not allowed by MarketLab until written permission is recorded |
| Public repository source | No special ban on publishing an independently written client was located; data rights are separate | Client code may be public; never publish price payloads or quote fixtures before rights clearance |

**Draft inquiry to GMO Coin (not sent):**

> GMO Coin FX Public APIについて、個人が認証不要のPublic APIから取得したレートを、個人のAndroid端末上で表示し、端末内だけに保存し、実注文を行わない仮想FXの損益計算に使用することは可能でしょうか。データの保存期間、キャッシュ、スクリーンショット、アプリの公開配布、第三者への再配信、およびPublic WebSocketの継続受信について、許可される範囲と適用される利用条件をご教示ください。ソースコードを公開リポジトリで公開することと、実レート値を公開・再配信することは分けて確認したいです。

外部問い合わせはOwner承認前に送信しません。許諾回答を受けた場合は、対象用途・期間・地域・配信形態・表示帰属・保存条件を記録し、該当する用途だけを有効化します。

### 12.6 Synthetic replay and OHLC contract for Phase 1A

- `SyntheticMarketDataSource` is a finite replay source. It accepts a fixed seed, pair, start timestamps, tick increment and named scenario; it has no network client or wall-clock random input. Same configuration yields identical event/quote sequences. Every quote and candle carries `QuoteSource.Synthetic(scenarioId, seed)`, a session identity and a source-local event ordinal. Concurrent starts are idempotent, stop/cancellation fence the active session, finite completion stops the source, and multiple collectors observe one multicast stream.
- Supported scenarios cover seeded normal movement, rising/falling movement, a shock, spread widening, market closed, disconnect/reconnect, stale availability, missing updates, exact duplicates and an older out-of-order event. Each anomaly is an explicit event/availability state; it is not repaired by fabricating a price.
- The source Flow carries connection, market-status, availability, gap and quote events, all session-tagged and ordered by the source-local event ordinal. `start()` and `stop()` are explicit suspend lifecycle calls. There is no order, private API, credential or arbitrary endpoint capability on the interface.
- `Timeframe` is limited to 1m, 5m, 15m and 1h. Windows are UTC epoch-aligned and half-open `[start, end)`. `CandleAggregator` defaults to MID `(bid + ask) / 2`; BID and ASK are explicit alternatives. It emits a provisional candle on each eligible quote and finalizes on a monotonic watermark. Coverage tracking emits `MissingPeriod` after finalization even when no bar is open. Late quotes for watermarked or interrupted windows are rejected before they can mutate sequence/gap state. Closure, gap, disconnect and reconnect causes are distinct; interrupted bars are labeled and sessions are never mixed.
- OHLC values use exact `BigDecimal`; each candle retains pair, source, timeframe, UTC start and selected basis. There is no volume field because ticker ticks are not traded-volume observations.

## 13. Updated development roadmap

| Phase | Scope | Deliverable | Gate |
| --- | --- | --- | --- |
| 0-R1 | Complete common quote contract, data-rights decision table and staged roadmap | Updated design and unsent inquiry draft | Phase 0 is integrated; usage rights remain an explicit open item |
| 1A | Provider-independent market-data types, read-only Flow contract, deterministic synthetic source, OHLC generation and anomaly state handling | JVM core, tests, Cloud verification, CI and Draft PR | `MARKETLAB_PHASE_1A_COMPLETE`; Owner separately decides whether to merge |
| 1B | GMO read-only public feed integration, persisted/live quote display and live-price virtual simulation | Not in 1A | Separate Owner approval and data-use rights confirmation required first |
| 2A | Synthetic-only pure Kotlin/JVM virtual execution and JPY ledger design; implementation is separately gated | `docs/phase-2a/PHASE_2A_VIRTUAL_LEDGER_DESIGN.md` (design only in this task) | Separate implementation instruction after PR #3 integration review; no live data dependency |
| 3 | Android lifecycle, battery, accessibility and operational readiness for the approved experience | Validation plan and evidence | Owner approval; no 24/7 service guarantee without evidence |
| 4 | Virtual-only release decision | Release candidate and disclosures | Separate explicit Owner approval; real-money paths remain permanently prohibited |

Phase 1A is independent of the GMO usage-rights decision: synthetic market data can exercise the common types, state transitions, freshness rules and candles without contact to a live feed. Phase 1B remains blocked until both a separate implementation decision and acceptable written terms exist. No fee-based source, cloud product or service is proposed.

## 14. Phase 0 residual issues

- GMO terms do not conclusively answer local display, storage, virtual P/L use or redistribution. The inquiry draft above is pending Owner decision and has not been sent.
- Public REST rate limits were not specified in the reviewed reference; do not treat that as unlimited access.
- Broker rules and API constraints can change. If Phase 1B is considered later, re-check the official API guide, product rules and terms at that time.
- The proposed simulator is intentionally simplified and will use synthetic inputs, FIFO and partial closes; it has no broker queue/liquidity model and is not a guarantee of actual FX execution.
- Phase 1B, Phase 2A implementation, always-on monitoring, live-price retention and production UI remain separate decisions. Phase 2A does not authorize Phase 1B or any real-market data use.
