# Local E2E Run Setup (Backend + Operator Console)

## 1. Prerequisites
- **Java 21 LTS** + **Maven 3.9+**
- **PostgreSQL 15+** running locally on `localhost:5432` with database `muleguard`
- **Node.js 20+** (for `frontend/`)

## 2. Configure Environment (`.env`)
Copy `.env.example` to `.env` in the repository root and set your local values:
```bash
cp .env.example .env
```
Minimum required keys in `.env`:
- `SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/muleguard`
- `POSTGRES_USER=<your_postgres_user>`
- `POSTGRES_PASSWORD=<your_postgres_password>`
- `MULEGUARD_HMAC_SALT=<random_32_byte_hex_secret>`

Optional non-dev API key guard for `/api/v1/**`:
- `MULEGUARD_REQUIRE_API_KEY=true`
- `MULEGUARD_API_KEY=<your_api_key>`

## 3. Start Backend & Frontend
Terminal 1 (Spring Boot switch + embedded XGBoost4J):
```bash
mvn spring-boot:run
```

Terminal 2 (Vite + React Operator Console on `http://localhost:5173`):
```bash
cd frontend
npm install
npm run dev
```

## 4. Run E2E Smoke Test
Windows (PowerShell):
```powershell
.\scripts\smoke-e2e.ps1
```

macOS / Linux:
```bash
./scripts/smoke-e2e.sh
```
