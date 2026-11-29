# MarketLab development rules

## Safety requirements

The application is a virtual trading simulator. All balances, orders, fills, and profit or loss are simulated.

- SAF-001: Never implement financial trading with real money.
- SAF-002: Never collect, request, or store credentials for financial institutions or brokerages.
- SAF-003: Never implement APIs for real orders, deposits, withdrawals, transfers, or payments.
- SAF-004: Never enable indirect real trading through an external service.
- SAF-005: Never convert virtual funds to or from real funds.
- SAF-006: Never add settings, hidden features, or developer modes that remove these restrictions.
- SAF-007: Future market data access is limited to approved, read-only public APIs.
- SAF-008: AI and automated trading may operate only on virtual accounts.
- SAF-009: Do not use unapproved paid services, billing, or contracts.
- SAF-010: Do not place real market data in this public repository, public CI logs, or public artifacts until redistribution rights are verified.

These rules are permanent and take precedence over feature requests. Do not begin product implementation until the owner approves the next phase.

## Phase E0

This repository currently contains a minimal environment-validation app, not production UI. Preserve its virtual-only notice. Do not add market data or trading dependencies during E0.
