# AG-R03 Future Acceptance Condition

Current A-γ enforcement is limited to ordinary product-code misuse prevention for the synthetic-only ledger. `QuoteSource.Synthetic` carries a scenario identifier, but that identifier is metadata and is not proof of issuer identity or permission.

Before any external provider data is introduced, the integration must structurally prevent a provider quote from being re-labeled as synthetic and accepted by the ledger. Acceptance must depend on a controlled source boundary that preserves verified origin and cannot be obtained from a public flag, string, or caller-created quote. This future condition does not authorize an external connection or change the current synthetic-only scope.
