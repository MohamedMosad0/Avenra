# Avenra

Avenra is an Android e-commerce application built with Kotlin and Jetpack Compose, backed by a supporting Node.js REST API. It demonstrates a feature-oriented MVVM approach, local persistence, authenticated user sessions, server-validated checkout, and order history.

## 📥 Download APK

Download and install the latest available Android release:

[**Download the latest Avenra APK**](https://github.com/MohamedMosad0/Avenra/releases/latest/download/app-release.apk)

For release notes and previous versions, visit the [GitHub Releases](https://github.com/MohamedMosad0/Avenra/releases) page.

## Features

- **Authentication:** Sign-up, sign-in, sign-out, profile retrieval, and persisted user sessions.
- **Home & Catalog:** Home banners, featured products, categories, subcategories, and product search.
- **Product Details:** Product information, image gallery, size/color variants, discounts, and stock availability.
- **Wishlist:** Add, remove, and toggle saved products.
- **Cart:** Local cart persistence, quantity updates, and product-variant snapshots.
- **Checkout:** Shipping address validation, Standard/Express delivery, server-generated checkout quotes, and stock/price revalidation.
- **Orders:** Authenticated order creation and account-scoped order history.
- **UI States:** Loading, empty, error, and network failure states.

## Technology Stack

### Android
- Kotlin
- Jetpack Compose and Material 3
- Feature-oriented MVVM
- Kotlin Coroutines and Flow / StateFlow
- Navigation Compose
- Retrofit, OkHttp, and Gson
- Hilt
- Room
- EncryptedSharedPreferences (session storage)
- Coil

### Supporting Backend
- Node.js and TypeScript
- Express
- REST API
- JSON-based seed/catalog and persistent order storage

### Engineering & CI
- Gradle Kotlin DSL and Version Catalog
- JDK 17
- GitHub Actions
- JUnit and kotlinx-coroutines-test (Android unit tests)

## Architecture

The Android client follows a feature-oriented MVVM structure. UI screens observe immutable UI state exposed by ViewModels. ViewModels coordinate operations through repositories, which isolate remote API and local database access.

Hilt supplies ViewModels and repositories and shares the Retrofit client, Room database, and encrypted session storage across the app.

```text
Jetpack Compose Screen
        |
        v
     ViewModel
   (StateFlow UI State)
        |
        v
    Repository
     /     \
    v       v
 Retrofit   Room
    |
    v
 REST API
```

### Main Android package areas

- `presentation/` — Feature screens, ViewModels, and UI state.
- `domain/model/` — App-facing models and result types.
- `data/remote/` — Retrofit API definitions and network DTOs.
- `data/repository/` — Data coordination and mapping.
- `data/local/` — Room database, DAOs, entities, and session storage.
- `navigation/` — Compose navigation graph.
- `ui/` — Shared UI components, foundations, and theme.

This is a pragmatic MVVM implementation with domain models and repository boundaries; it does not currently use a separate use-case layer or a full multi-module Clean Architecture setup.

## Application Lifecycle & Data Persistence

1. **Process start:** `MainActivity` sets the Compose content and launches the root navigation host.
2. **Initial destination:** The navigation graph starts at Home.
3. **Session restoration:** The session storage loads the previously saved user profile and token from encrypted shared preferences.
4. **Session validation:** `MainActivity` launches an asynchronous profile request to validate the saved authentication session alongside the initial UI.
5. **Local data:** Cart and wishlist records are persisted locally in Room and can be observed as Flows.
6. **Remote data:** Catalog, account, checkout, and order operations communicate with the REST API through repositories.
7. **Sign-out / invalidation:** Session credentials and the locally cached user profile are cleared when the session is ended or invalidated.

Local cart and wishlist persistence is separate from the authenticated server-side order history.

## Checkout & Order Handling

The backend is authoritative for product prices, discounts, delivery fees, quote validity, stock availability, and order creation.

- The app requests a checkout quote from the backend.
- The backend recalculates the order and validates current stock and prices.
- Quotes expire after 15 minutes.
- The app submits the confirmed quote to create the order.
- Order creation uses an `Idempotency-Key`. If confirmation is uncertain, the same app process keeps the original quote and key available for an explicit retry in the same session.
- The backend persists order state and handles stock reservation/reconciliation.

Delivery options currently include Standard (50 EGP) and Express (100 EGP).

**Payment is simulated only.** The app uses a demonstration cash-on-delivery flow.

## MVP Limitations

- The hosted backend can sleep when idle. When Home detects that the backend is starting, it waits for readiness for up to 90 seconds, then tries loading the catalog again if the server is ready. A generic network timeout can still surface as a connection error.
- Pending checkout state is kept in memory. Closing the app process can discard the original quote and idempotency key. Check Order History before resubmitting after an interrupted checkout.
- Backend account and order data use JSON files. Data durability depends on the host retaining those files. The backend prunes completed order records after 30 days and caps the retained history at 10,000 orders across accounts.

## Backend

The backend is a supporting service for the Android client. It provides catalog, authentication, checkout, and order endpoints. Its setup, endpoint contract, and development scripts are documented in [backend/README.md](backend/README.md). The API behavior is also described in [docs/backend-api-spec.md](docs/backend-api-spec.md).

For local backend configuration, copy `backend/.env.example` to `backend/.env` and adjust the values as needed. Do not commit secrets or production credentials.

## Testing & Build

### Android

Requirements:
- Android Studio with Android SDK
- JDK 17
- Android 8.0 (API 26) or later for the configured minimum SDK

Run Android unit tests:

```bash
./gradlew testDebugUnitTest
```

Build a debug APK:

```bash
./gradlew assembleDebug
```

On Windows PowerShell, use `.\gradlew.bat` instead of `./gradlew`. Debug builds use the production HTTPS API by default. Set `AVENRA_DEBUG_BASE_URL` to use a local backend.

### Backend

With Node.js 18+:

```bash
cd backend
npm install
cp .env.example .env
npm test
npm run dev
```

On Windows PowerShell, use `Copy-Item .env.example .env` instead of `cp`.

### Continuous Integration & Releases

GitHub Actions runs Android unit tests, builds a debug APK, and runs backend tests on `main` and its pull requests. The release integration branch and owner-dispatched builds on `main` also build a signed release APK after the test jobs pass. CI checks the APK's application ID, version, signature, and signing certificate fingerprint before uploading the artifact. A GitHub Release can then attach that verified APK.

- [Latest GitHub Release](https://github.com/MohamedMosad0/Avenra/releases/latest)
- [GitHub Actions](https://github.com/MohamedMosad0/Avenra/actions)

## Screenshots

<p align="center">
  <img src="docs/screenshots/home.jpg" width="220" alt="Home screen">
  <img src="docs/screenshots/categories.jpg" width="220" alt="Categories screen">
  <img src="docs/screenshots/catalog.jpg" width="220" alt="Catalog screen">
</p>

<p align="center">
  <img src="docs/screenshots/login.jpg" width="220" alt="Sign-in screen">
  <img src="docs/screenshots/signup.jpg" width="220" alt="Sign-up screen">
  <img src="docs/screenshots/wishlist.jpg" width="220" alt="Wishlist screen">
</p>

<p align="center">
  <img src="docs/screenshots/cart.jpg" width="220" alt="Cart screen">
  <img src="docs/screenshots/checkout.jpg" width="220" alt="Checkout screen">
</p>

## Project Structure

```text
app/        Android application
backend/    Supporting TypeScript / Express REST API
docs/       API/design references and screenshots
.github/    GitHub Actions workflows
```

## License

This project is licensed under the MIT License. See [LICENSE](LICENSE) for details.
