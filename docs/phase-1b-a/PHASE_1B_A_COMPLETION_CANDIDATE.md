# Phase 1B-A — Completion Candidate

## Status

This document records the Phase 1B-A candidate state for independent review. It does not declare Phase 1B-A complete and does not authorize Draft removal or merge.

- Local A-γ verification: accepted (`A_GAMMA_LOCAL_ACCEPTED`).
- AG-R01/AG-R02: locally accepted; RC-01/RC-02 corrections are included in the candidate source.
- Android execution: pending. Room runtime assertions, API 26/36 Formal, and process-death/recovery execution remain unverified until the existing Android Formal workflow runs against the candidate HEAD.
- Required CI and independent review: pending.

## Scope and accepted work

Phase 1B-A established provider descriptors, data-kind separation, purpose-specific usage policy, fail-closed handling for unknown providers and conditions, provenance-aware derived fixtures, and policy re-evaluation. A-α through A-γ remain synthetic-only. `TP-FOUNDATION-PASS` and `A_GAMMA_LOCAL_ACCEPTED` describe the accepted foundation and local enforcement evidence; they are not Phase 1B-A completion or merge approval.

AG-R01 limits persistence snapshots to the synchronous canonical `VirtualLedger` committer scope. Snapshot copies, ordinary reads, and decoded values do not carry that permission. The scope is one-shot, thread-local, and cleared in `finally`; Room validates before serialization and database writes. RC-01 exercises revision conflicts through two canonical ledgers and two Room instances. RC-02 covers one-use, nesting, thread separation, and normal/exception scope cleanup.

AG-R02 preserves legacy synthetic scenario identifiers as metadata rather than treating scenario names as issuer proof. JSON decoding, replay, independent audit, restore, and post-restore synthetic quote continuation are covered by JVM regression tests. Existing financial and persistence contracts remain unchanged: synthetic-only execution, exact decimal financial values, JPY accounting, bid/ask execution sides, FIFO settlement, append-only input history, revision CAS, atomic Room commits, replay, and audit.

## Data-use and safety boundary

No external provider is connected. Unknown or unverified provider data remains denied by default. Synthetic input is the only market data accepted by the virtual ledger. A scenario ID is not proof of source authenticity and cannot authorize external data to be relabelled as synthetic.

SAF-001–SAF-010 remain in force. Real-money trading, actual financial orders, credentials, private APIs, deposits, withdrawals, transfers, payments, real-market data ingestion/use, unapproved paid services, and any real-funds mode remain prohibited.

## AG-R03 future condition

Before any external provider integration, the provider boundary must structurally preserve verified origin and prevent provider data from being relabelled as synthetic. This future condition is not an approval to add a provider connection. The detailed condition remains in [`AG_R03_FUTURE_CONDITION.md`](AG_R03_FUTURE_CONDITION.md).

## Verification still required

The candidate must be reviewed against its final HEAD. Required CI, Android Formal API 26 and API 36, all 17 connected instrumentation tests, and the five separate host-only process stages must pass. Connected runs may skip only those five host-only methods; each host-only stage must then execute in its own host-driven run. JUnit XML, process identity evidence, and API-specific artifacts must correspond to the same candidate HEAD.

Until those results are reviewed, the state remains a completion candidate with Android verification pending. No completion, merge, or subsequent phase is implied.
