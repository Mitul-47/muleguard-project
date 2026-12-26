# MuleGuard Workspace Rules (AGENTS.md)

## Tech Stack & Environment
- macOS native development: Java 21 LTS, Spring Boot 4.2.1 (Jakarta EE 11: use `jakarta.*`, never `javax.*`), Maven.
- Database: Local macOS PostgreSQL (Postgres.app) on `localhost:5432` (database `muleguard`) via Spring Data JPA. Do NOT add Docker or `docker-compose.yml`.
- Embedded ML: XGBoost4J (`ml.dmlc:xgboost4j_2.13`) natively inside the JVM (requires `brew install libomp` on macOS). Do NOT create a Python microservice.
- Frontend: Vite + React + TypeScript + Tailwind CSS + Cytoscape.js inside `frontend/`.

## Secrets & Git Hygiene
- NEVER hardcode passwords, database credentials, or HMAC salts in `application.properties` or Java source files.
- Always reference secrets via environment variables loaded from `.env` (`spring.config.import=optional:file:.env[.properties]`).
- Keep `.env` and `data/` listed in `.gitignore`, and keep `.env.example` updated whenever a new environment variable is introduced.

## Architecture Constraints
- Keep the entire backend as ONE modular monolith under `com.muleguard` with 6 domain packages:
  `simulator`, `bank`, `privacy`, `graph`, `ml`, `switchcore` (plus `config` for properties).
- ZERO hardcoded bank counts or 3-value `BankId` enums. Always use `String bankId` (e.g., `BANK_A`, `BANK_B`, ...)
  driven dynamically by `muleguard.sim.bank-count` in `application.properties`.
- Canonical Live Currency: INR (₹) across simulation, ledgers, PostgreSQL, and UI.
  ML features MUST remain currency- and scale-invariant (`log_amount_to_window_median` and `sender_amount_ratio`).
- STRICT Privacy Boundary: Raw customer PII (names, raw account IDs, balances) must NEVER leave `com.muleguard.bank`.
  Only `TokenizedTransferEvent` may cross into `switchcore`, `graph`, and `ml`.
- `com.muleguard.graph.TemporalGraphExtractor` MUST remain pure Java with ZERO Spring annotations
  so `offline-training/` can import and run the exact same class.
- PostgreSQL Hot-Path Rule: Persist ONLY flagged/frozen cases (and optional periodic rollups) via JPA.
  NEVER call `.save()` on normal background transfers row-by-row.
- ML Hot-Path Rule: Use `inplace_predict` (or leak-free pooled handles) on every transfer.
  Invoke `predictContrib` (TreeSHAP) LAZILY only when score >= `muleguard.ml.watch-threshold`.

## Frontend Reference Contract
- Before planning or editing anything inside `frontend/`, ALWAYS read `frontend.md` (project root)
  and `docs/api-contract.md` in full.
- Treat `frontend.md` as authoritative for layout, styling, and UX. Flag any mismatch with
  `docs/api-contract.md` in the Implementation Plan before writing code.
- Performance Rule: Never trigger a full Cytoscape layout pass per edge.
  Use preset bank cluster coordinates, `cy.batch()`, buffered WebSocket flushing, and a ~150-edge cap.
