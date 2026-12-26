# Repository Guidelines

## Project Structure & Module Organization

- `src/main/`: Electron lifecycle, data retrieval, playback, danmu, and IPC; `src/preload/`: typed bridge; `src/shared/`: shared APIs, pure playback/user-state/hash helpers; `src/renderer/`: shared React UI & responsive CSS (Desktop + Tablet + Phone).
- `src/mobile/`: browser-clean `window.panda` runtime (`vite.mobile.config.ts` → `dist-mobile/`) reused by Android Phone/Tablet and iPhone/iPad.
- `android/app/src/main/`: Kotlin thin WebView + loopback proxy shell for Android Phone & Tablet (API 24+); `ios/App/`: Swift thin WKWebView + `NWListener` loopback proxy shell for Universal iPhone & iPad (iOS/iPadOS 15.0+).
- `tv/app/src/main/`: Kotlin native Android TV client (API 21+); `resources/`: manifests, search indexes, and licenses; `scripts/`: probes, checks, and release tooling; `docs/`: plans, screenshots, and reports. Use `.tmp/` for scratch output.

**UI verification:** Use the actual `src/renderer/`, `dist-mobile/`, and `tv/app/` implementations and their compiled output. Test fixtures belong at network or IPC boundaries. Build new behavioral regressions against production code.

## Build, Test, and Development Commands

Use Node.js 24 and npm; Android/TV builds use JDK 21 and Android SDK/build-tools 37; iOS builds use macOS + Xcode 16 + XcodeGen.

- `npm ci`: install locked dependencies.
- `npm run dev`: launch Electron development mode.
- `npm run typecheck`: check strict TypeScript; `npm run check:rules`: rule literal guard.
- `npm test`: run Vitest once; `npm run test:release`: test release tooling.
- `npm run build`: compile desktop bundles into `out/`; `npm run build:mobile`: compile mobile/tablet bundle into `dist-mobile/`.
- `npm run dist -- --publish never`: create a Windows x64 NSIS installer in `release/`.
- `npm run test:e2e:fixture` / `npm run test:e2e`: offline fixture / live network desktop UI tests (build first; generate offline media once with `npm run test:media`).
- From `android/` (after copying `dist-mobile/` to `android/app/src/main/assets/web/`), run `.\gradlew.bat testDebugUnitTest lintRelease assembleRelease`.
- Run `npm run build:tvbox` from the repository root, then run `.\gradlew.bat testDebugUnitTest lintRelease assembleRelease` from `tv/`.

## Coding Style & Naming Conventions

Use two-space indentation in TypeScript/TSX/Swift and four spaces in Kotlin. Follow each file’s existing quote and semicolon style. Use PascalCase for components/classes, camelCase for functions/variables, and kebab-case for utility modules (`player-model.ts`). No ESLint or Prettier config exists; rely on `typecheck`, Android lint, and Xcode build checks.

## Testing Guidelines

Vitest discovers `tests/**/*.test.ts` and `src/**/*.test.ts`; Playwright uses `e2e/**/*.spec.ts`; JUnit 4 uses `*Test.kt` under `android/app/src/test/` and `tv/app/src/test/`; XCTest uses `ios/Tests/`. Run live Electron tests serially. Shared-rule changes require `node scripts/export-tv-vectors.mjs` and TV checks.

## Commit & Pull Request Guidelines

Follow `type(scope): summary` (e.g. `feat(mobile): unify phone and tablet client`). PRs should describe changed behavior, link related issues, and list validation results or screenshots for UI changes.

## Architecture & Configuration

Keep Electron requests, credentials, normalization, and playback resolution in `src/main/`; mobile shells keep a token-authenticated `127.0.0.1` proxy + app-private storage so `src/renderer/` always talks to `window.panda` without branching on platform internals. Keep desktop CSS untouched by scoping mobile/tablet adaptations under `.app[data-mobile]`. Preserve desktop/TV rule parity, Android API 24+ (mobile) / API 21+ (TV), and iOS/iPadOS 15.0+ compatibility. Exclude signing keys, cookies, `.env`, and machine-specific `local.properties` / `keystore.properties` from Git. Consult Context7 before using library-specific APIs.
