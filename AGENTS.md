# AGENTS.md — Droid Containers

Guidance for coding agents working in this repository.

## Project Overview

**Droid Containers** (`cn.yzapp.androidcontainer`) is a standalone multi-module Android app (Kotlin + Jetpack Compose + Material 3) that pulls and runs Docker/OCI images **without root and without Termux** using **proot** user-space containers (`arm64-v8a` / `x86_64`).

It also embeds:
- A Ktor Web console and REST API (`/api/v1/*`, Bearer token auth)
- A Docker Engine API compatibility subset (v1.43) fronted by a raw TCP hijack proxy for `POST` `Upgrade: tcp`
- Compose-style YAML orchestration (`kaml`)

## Toolchain & Versions

Managed in `gradle/libs.versions.toml` and `settings.gradle.kts`:
- **AGP**: `9.1.1` / **Gradle**: `9.3.1` / **JDK**: `21` (compiled with `JavaVersion.VERSION_17` target)
- **Kotlin**: `2.3.20` / **KSP**: `2.3.12` / **Coroutines**: `1.11.0`
- **SDK**: `compileSdk = 37`, `targetSdk = 36`, `minSdk = 26`
- **UI**: Jetpack Compose BOM `2026.09.00`, Material 3, Navigation 3 (`1.1.7`)
- **Storage**: Room `2.8.5` (schema export enabled in `core/data/schemas`), DataStore `1.2.1`
- **Networking / Server**: OkHttp `5.5.0`, Ktor `3.6.0` (CIO), `kotlinx.serialization` `1.11.0`
- **Compression / YAML**: `com.github.luben:zstd-jni:1.5.7-6@aar`, `kaml` `0.104.0`
- **Testing**: JUnit 4, `kotlinx-coroutines-test`, Turbine, Robolectric `4.17`

## Module Layout

Dependency direction: `app` → `feature:*` → `core:{data,model,designsystem,common}` → `core:engine`.

- `:app` — Application shell, Navigation 3 wiring, foreground services (`DataSyncService`, `ServerService`, `ContainerRuntimeService`), `FileProvider`
- `:core:model` — Pure JVM Kotlin models (`Image`, `Container`, `PullProgress`, `EngineErrorCode`, `EngineException`)
- `:core:common` — Pure JVM dispatchers and ABI detection
- `:core:designsystem` — Material 3 theme and shared Compose components
- `:core:network` — OkHttp module placeholder
- `:core:engine` — Container engine:
  - `oci/ImageRef.kt`, `oci/OciRegistryClient.kt` (OCI Registry V2, Bearer token auth with realm rewrite + upstream fallback)
  - `pull/PullEngine.kt` (multi-mirror fallback, blob cache, progress flow)
  - `tar/TarExtractor.kt` (gzip/zstd layer extraction), `load/DockerLoadImporter.kt`
  - `proot/` (`ProotRuntime`, `ContainerManager` with tee log pump & line-oriented `exec` stdin bridge)
  - `terminal/PtyJni.kt`, `terminal/TerminalSession.kt` (see `libpty.so` caveat below)
  - `compose/` (YAML parser & template codegen via `generateTemplateSources` Gradle task)
  - Prebuilt 64-bit native libs under `core/engine/src/main/jniLibs/{arm64-v8a,x86_64}/`: `libproot.so`, `libproot_loader.so`, `libandroid-shmem.so`, `libtalloc.so`
- `:core:billing` — Free (`cn`-derived) `EntitlementRepository` (`FreeEntitlementRepository`, `DistributionChannel.paidTemplatesVisible = false`, no Google Play Billing dependency)
- `:core:data` — Room DB (`InventoryDatabase`), DataStore settings, repositories (`ImageRepository`, `ContainerRepository`, `ComposeRepository`, `SettingsRepository`), `UpdateCheckerGraph` (GitHub Releases)
- `:core:server` — Embedded Ktor CIO server:
  - `RemoteHttpServer.kt` — Manages Web console engine and Docker engine + proxy
  - `DockerTcpHijackProxy.kt` — Raw TCP front-proxy for Docker API port
  - `DockerRoutes.kt` — Read endpoints (`/_ping`, `/info`, `/version`, `/containers/json`, `/containers/{id}/json`, `/containers/{id}/top`, `/containers/{id}/logs`, `/images/json`, `/images/{name...}`, `/events`, `/system/df`)
  - `DockerWriteRoutes.kt` — Write endpoints (`create`, `start`, `stop`, `kill`, `restart`, `wait`, `attach`, `rm`, `rename`, `/build` → 501, `/images/create`, `DELETE /images/{name...}`, `/exec/*`), `ExecRegistry`, `DockerWriteState`
  - `DockerJson.kt` — v1.43 JSON builders, `repoTag`, `resolvePullRef`, `canonicalImageRef`, `findImageForDocker`, `decodeImagePath`, `shellJoin`
- `:feature:dashboard`, `:feature:images`, `:feature:containers`, `:feature:compose`, `:feature:settings` — Compose screens and ViewModels

## Build & Test Commands

```bash
# Build debug APK (outputs app/build/outputs/apk/debug/app-debug.apk)
./gradlew :app:assembleDebug

# Run unit tests for server and engine modules
./gradlew :core:server:testDebugUnitTest :core:engine:testDebugUnitTest

# Run a single test class
./gradlew :core:server:testDebugUnitTest --tests "*.DockerHelpersTest"
./gradlew :core:engine:testDebugUnitTest --tests "*.OciRegistryClientTest"
```

Keep the built APK copied to `./app-debug.apk` at the repo root when the user asks to export/update it after changes.

## Environment Constraints & Critical Rules

1. **No product flavors**: All `global`/`cn` product flavors and `play` buildType were removed and the free `cn` implementation was folded into `main`. Keep a single APK output path: `app/build/outputs/apk/debug/app-debug.apk`.
2. **Signing & keystores**: Never modify `debug.keystore`, `debug.keystore.base64`, or the `signingConfigs` (`release` and `debugConfig`) in `app/build.gradle.kts`.
3. **No NDK / CMake in this container**: `externalNativeBuild` was stripped from `core/engine/build.gradle.kts`. `libproot.so`, `libproot_loader.so`, `libandroid-shmem.so`, and `libtalloc.so` are committed prebuilt in `jniLibs/`. `PtyJni.kt` guards `System.loadLibrary("pty")` with `try/catch (UnsatisfiedLinkError)` and exposes `PtyJni.isAvailable`; `TerminalSession.open()` throws `EngineException` cleanly when unavailable.
4. **No emulator / ADB / instrumented tests**: Never rely on `adb` or `androidTest/`. Use local JVM unit tests and Robolectric only.
5. **Repositories**: `settings.gradle.kts` uses `google()`, `mavenCentral()`, and `gradlePluginPortal()` (do not reintroduce the Tencent Cloud mirror).
6. **Metadata sync**: Keep `metadata.json` `"name"` in sync with `app_name` in `app/src/main/res/values/strings.xml`, and preserve `"majorCapabilities": ["MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API"]`.
7. **Secrets**: Never create or read `local.properties`. This project does not currently require API keys.
8. **SDK / version stability**: Do not bump `compileSdk`, `targetSdk`, `minSdk`, AGP, Kotlin, or Gradle versions unless required to resolve a concrete build failure.

## Key Architectural Notes (Do Not Break)

### Docker TCP Hijack Proxy (`DockerTcpHijackProxy.kt`)
Ktor `3.6.0` CIO's `io.ktor.http.cio.HttpBodyKt.expectHttpUpgrade()` **hardcodes `method == HttpMethod.Get`**. Docker CLI sends `POST /containers/{id}/attach` and `POST /exec/{id}/start` with `Connection: Upgrade` / `Upgrade: tcp`, which **always throws `IllegalStateException` (HTTP 500)** inside Ktor CIO.
- `RemoteHttpServer.startDocker(port, bindLan)` binds Ktor CIO to `127.0.0.1:<ephemeral>` and fronts it with `DockerTcpHijackProxy` on the public `(host, port)`.
- `DockerTcpHijackProxy` handles `POST` TCP upgrade requests directly with `HTTP/1.1 101 UPGRADED`, enforces the `Origin` CSRF guard (`403`), selects `raw-stream` (TTY) vs `multiplexed-stream` (8-byte framed, non-TTY), forwards stdin lines (handling `\r`, `\n`, backspace, and Ctrl-D), and transparently proxies all other HTTP traffic to Ktor.
- Also note: in Ktor 3, `OutgoingContent.ProtocolUpgrade.status` is `final` and cannot be overridden.

### Docker Image Reference Matching (`DockerJson.kt`)
Docker CLI and Compose mix short and fully qualified Docker Hub names (`nginx:alpine`, `library/nginx:alpine`, `docker.io/library/nginx:alpine`, `index.docker.io/library/nginx:alpine`).
- Always use `DockerJson.canonicalImageRef()` and `DockerJson.findImageForDocker()` when resolving images or filtering (`reference`, `ancestor`) in Docker API routes.
- Use `DockerJson.resolvePullRef(fromImage, tag)` for `POST /images/create` and `DockerJson.decodeImagePath(segments)` for multi-segment/percent-encoded image paths.
- Keep `Created` as Unix **seconds** (not ms) in `/images/json`, `/containers/json`, and `/system/df`.

### Registry Token Auth (`OciRegistryClient.kt`)
- `obtainToken()` rewrites `WWW-Authenticate` `realm` to the active mirror host first. If the mirror returns HTTP `404` and the original realm is on a different host, it immediately falls back to the original realm URL.
- Token retries are intentionally short (`TOKEN_ATTEMPTS = 2`, `TOKEN_RETRY_DELAY_MS = 2_000L`) so missing/local-only images (e.g. `build:` services in Compose) fail quickly instead of holding `ImageRepository.pullMutex` for minutes.
- `POST /build` intentionally returns `501 Not Implemented` because `proot` cannot run BuildKit/overlayfs builds.

### Packaging Requirements for `proot`
Keep in `app/build.gradle.kts` and `core/engine/build.gradle.kts`:
- `jniLibs.useLegacyPackaging = true` (API 29+ requires exec from `nativeLibraryDir`)
- `keepDebugSymbols.add("**/libproot.so")` and `keepDebugSymbols.add("**/libproot_loader.so")` (stripping breaks `proot`)
- `abiFilters += listOf("arm64-v8a", "x86_64")`

### Localization & Resources
- Four locales exist for strings: `values/` (English default), `values-zh/`, `values-ru/`, `values-ja/`.
- All settings strings for the update checker live in `feature/settings/src/main/res/values*/strings_update.xml` (kept separate so they never overwrite `strings.xml`).
