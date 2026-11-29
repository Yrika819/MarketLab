# Paper trading only

MarketLab is a personal market simulation. Funds, orders, fills, and profit and loss are virtual. The app must never handle real funds.

## Permanent requirements

- SAF-001: No real-money financial trading.
- SAF-002: No collection, request, or storage of bank, financial institution, or brokerage credentials.
- SAF-003: No API for real orders, deposits, withdrawals, transfers, or payments.
- SAF-004: No indirect real trading through an external service.
- SAF-005: No conversion between virtual and real funds.
- SAF-006: No setting, hidden feature, or developer mode may disable these requirements.
- SAF-007: Future market data access may use only approved read-only public APIs.
- SAF-008: AI and automation may operate only on virtual accounts.
- SAF-009: No unapproved paid service, billing, or contract.
- SAF-010: Until redistribution rights are verified, real market data must not be stored in the public repository, public CI logs, or public artifacts.

These requirements are permanent and apply to application code, tests, workflows, and documentation. Changes that weaken them are prohibited.
