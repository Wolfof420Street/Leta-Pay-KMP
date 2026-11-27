# Leta Pay KMP

A non-custodial Kotlin Multiplatform (KMP) and Compose Multiplatform DeFi wallet paired with a Ktor backend for SIWE authentication, policy enforcement, spot pricing, and on-chain status tracking.

Users retain full custody of their private keys and sign transactions externally; the backend never stores private keys or executes custody-bearing operations.

---

## Architecture

```mermaid
graph LR
    Clients["Clients (Android · iOS · Desktop · Web)"] -->|HTTPS / RS256 JWT| Backend["Ktor Backend (backend-ktor)"]
    Backend --> Postgres[("PostgreSQL (Exposed + HikariCP)")]
    Backend --> Redis[("Redis (Rate Limit · Cache)")]
    Backend --> Coinbase["Coinbase APIs (Spot Price · Screening)"]
    Backend --> AI["OpenAI / Koog"]
    Backend --> Firebase["Firebase FCM"]
```

### Design Principles
- **Non-custodial by construction**: Authentication uses Sign-In With Ethereum (SIWE) with single-use persisted nonces and RS256 JWT + rotating refresh tokens. Transaction construction fails closed (`503 SERVICE_UNAVAILABLE`) unless an explicitly verified wallet-less construction boundary is enabled.
- **Shared business logic**: Domain models, repositories, validation (`SiweMessageValidator`), and Compose UI live in shared KMP modules (`core:*`, `feature:*`, `cmp-shared`), with platform-specific `SecureStorage` implementations (`EncryptedSharedPreferences` on Android, Keychain on Apple, fail-closed on unsupported native targets).
- **Resilient upstream integration**: Per-request timeouts (1.5s connect, 2s socket), strict HTTP status validation, zero-retry isolation on spot price fetches, and circuit breakers for external providers.

---

## Module Structure

| Module | Layer | Responsibility |
| :--- | :--- | :--- |
| `cmp-android`, `cmp-ios`, `cmp-desktop`, `cmp-web` | App Shells | Platform entry points (Jetpack Compose, SwiftUI/CocoaPods, JVM Desktop, Kotlin/JS) |
| `cmp-shared`, `cmp-navigation` | Shared UI | Cross-platform Compose screens and navigation graph |
| `feature:*` | Features | `auth`, `wallet`, `trade`, `chat`, `yield`, `agent`, `profile`, `settings` |
| `core:model`, `core:domain`, `core:data` | Domain & Data | DTOs, use cases, repository implementations, UDF `StateFlow` state |
| `core:network`, `core:database`, `core:datastore` | Platform & Storage | Ktor client, SQLDelight schemas, platform `SecureStorage` |
| `core:ai`, `core:ui`, `core:designsystem` | Shared Capabilities | Client-side intent parsing, Material 3 design tokens, UI primitives |
| `backend-ktor` | Backend Server | Ktor 3 API, Exposed ORM, Redis rate limiting/caching, SIWE & RS256 JWT auth, `/metrics` |
| `agentkit-sidecar` | Infra Sidecar | Isolated Node.js/TypeScript Express service with internal shared-secret auth and boundary guards |

---

## Tech Stack

- **Mobile / Multiplatform**: Kotlin 2.2, Compose Multiplatform, Koin, Ktor Client, SQLDelight, Kotlinx Serialization, Coroutines
- **Backend**: Ktor Server, JetBrains Exposed, PostgreSQL, HikariCP, Redis (Lettuce), RS256 JWT / JWKS, Micrometer + Prometheus, Koog / OpenAI
- **Testing & Quality**: JUnit 5, `kotlin.test`, Ktor `testApplication`, Detekt, Spotless (`ktlint`)

---

## Local Setup

### Prerequisites
- **JDK 17+** (JDK 21 recommended)
- **Docker** (for local PostgreSQL and Redis)
- **Node.js 18+** (for `agentkit-sidecar`)

### 1. Environment Configuration
```bash
cp secrets.env.template .env.dev
```
In development mode (`ktor.development = true`), `DevJwtKeyProvider` generates ephemeral RS256 keys automatically if `JWT_PRIVATE_KEY` / `JWT_PUBLIC_KEY` are unset.

### 2. Start Infrastructure
```bash
docker compose -f docker-compose.local.yml up -d
```

### 3. Run the Backend
```bash
./gradlew :backend-ktor:run
```

### 4. Run Client Targets
```bash
# Android
./gradlew :cmp-android:installDebug

# Desktop (JVM)
./gradlew :cmp-desktop:run

# Web (JS)
./gradlew :cmp-web:jsBrowserDevelopmentRun
```

---

## Testing & Quality Gates

| Check | Command | Notes |
| :--- | :--- | :--- |
| **Backend unit tests** | `./gradlew :backend-ktor:test --tests "com.letapay.backend.service.CoinbaseSpotPriceServiceTest"` | Runs without external Redis |
| **Full backend suite** | `./gradlew :backend-ktor:test` | Route integration tests expect Redis on `localhost:6379` |
| **KMP shared datastore tests** | `./gradlew :core:datastore:jvmTest` | Verifies `SessionSecretStorageContractTest` |
| **Static analysis** | `./gradlew detekt` | Kotlin multiplatform lint rules |
| **Formatting** | `./gradlew spotlessCheck` | Enforces ktlint formatting |
| **Sidecar typecheck & tests** | `cd agentkit-sidecar && npx tsc --noEmit` | Validates TypeScript types |

---

## Documentation

- [Architecture Overview](docs/ARCHITECTURE.md)
- [API Reference](docs/API_REFERENCE.md)
- [Local Development Guide](docs/LOCAL_DEV.md)
- [Backend Environment Variables](backend-ktor/ENV.md)
- [Deployment Guide](deployment.md)
- [Contributing](CONTRIBUTING.md)

---

## License

Licensed under the [Mozilla Public License 2.0](LICENSE).
