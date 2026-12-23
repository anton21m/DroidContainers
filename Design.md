# Droid Containers — Design Document

## Overview

**Droid Containers** (`cn.yzapp.androidcontainer`) is a standalone multi-module Android application (Kotlin + Jetpack Compose + Material 3) that pulls, builds, orchestrates, and runs Docker/OCI containers **without root and without Termux** using **proot** user-space containerization (`arm64-v8a` / `x86_64`).

---

## Architecture & Module Structure

Dependency direction: `app` → `feature:*` → `core:{data,model,designsystem,common}` → `core:engine`.

- **`:app`**: Application shell, Navigation 3 routing, foreground services (`DataSyncService`, `ServerService`, `ContainerRuntimeService`), and `FileProvider`.
- **`:core:model`**: Pure JVM Kotlin models (`Image`, `Container`, `PullProgress`, `EngineErrorCode`, `EngineException`).
- **`:core:common`**: Dispatchers (`DefaultDispatcherProvider`) and 64-bit host ABI detection.
- **`:core:designsystem`**: Material 3 theme and shared UI components.
- **`:core:billing`**: Free entitlement repository (`FreeEntitlementRepository`).
- **`:core:engine`**:
  - `oci/`: Pure-Kotlin OCI Registry V2 client (`OciRegistryClient`), image reference parser (`ImageRef`), Bearer token authentication with mirror rewrite + upstream realm fallback, and image config reader (`ImageDefaultEntry`).
  - `pull/`: Layered streaming `PullEngine` with multi-mirror failover, blob caching, and `Flow<PullProgress>` progress reporting.
  - `tar/`: Pure-Kotlin `TarReader` / `TarExtractor` supporting `TAR`, `GZIP`, and `ZSTD` (`zstd-jni`), whiteout handling, and symlink/hardlink extraction.
  - `load/`: `DockerLoadImporter` for offline `docker load` `.tar` archives.
  - `proot/`: `ProotRuntime` (command/bind assembly with `libproot.so`) and `ContainerManager` (process lifecycle, immediate-flush tee log pump, line-oriented stdin `exec` bridge, non-newline EOF trailing log flush).
  - `terminal/`: `PtyJni` (safely guarded `libpty.so` loader) and `TerminalSession`.
  - `compose/`: YAML orchestration parser (`ComposeParser` via `kaml`), topological dependency ordering, and `NamedVolumes` host volume directory sanitization & copy-on-first-use migration.
- **`:core:data`**: Room `InventoryDatabase`, DataStore preferences (`SettingsRepository`), `ContainerRepository`, `ImageRepository`, `ComposeRepository`, `AppLogger`, `DockerWriteState`, and GitHub Releases `UpdateCheckerGraph`.
- **`:core:server`**: Embedded Ktor CIO server providing both a Web Console + REST API (`/api/v1/*`) and a **Docker Engine API v1.43 compatibility daemon**.
- **`:feature:{dashboard,images,containers,compose,settings}`**: Jetpack Compose + Material 3 feature screens and ViewModels.

---

## Core Features

### 1. OCI Registry Pull & Image Inventory
- Resolves official Docker Hub short names (`alpine`, `nginx:alpine`) and custom registries (`ghcr.io/...`, `localhost:5000/...`).
- Automatic multi-mirror failover with custom user mirrors prioritized first.
- Streaming layer extraction into `engine/layers/<safe_name>/rootfs` alongside OCI image config (`ENV`, `Cmd`, `Entrypoint`, `WorkingDir`).
- `ImageRepository.registerImage` supports registering locally built (`docker build`) and committed (`docker commit`) rootfs images directly into Room inventory.

### 2. User-Space Container Runtime (`proot`)
- Executes Linux rootfs environments on unrooted Android devices via `libproot.so` and `libproot_loader.so`.
- Resolves relative command names (`ls`, `pwd`, `env`, `sh`) against guest `bin/`, `usr/bin/`, `usr/local/bin/`, `sbin/`, and `usr/sbin/` directories (`ContainerRepository.resolveCommand`), preserving shell fallback when needed.
- Injects `/etc/resolv.conf` dynamically from configured/system DNS servers (`ContainerDns`).
- Immediate `flush()` on every output byte in `ContainerManager.startOutputPump` and trailing non-newline byte draining in `readLogFrom` ensure short-lived commands (`pwd`, `ls`, `hello-world`) never lose output on fast exit.

### 3. Docker Engine API v1.43 Compatibility (`:core:server`)

#### Raw TCP Hijack Front-Proxy (`DockerTcpHijackProxy`)
- Fronts Ktor CIO on the public Docker port to handle `POST /containers/{id}/attach` and `POST /exec/{id}/start` with `Connection: Upgrade` / `Upgrade: tcp` (`HTTP/1.1 101 UPGRADED`), working around Ktor CIO's `GET`-only upgrade restriction.
- Supports both **raw TTY stream** (`-it`) and **8-byte multiplexed Docker stream** (`[type, 0, 0, 0, size...]`).
- Echoes interactive terminal characters (`\r\n`, printable ASCII, `\b \b` backspace) and forwards stdin lines (including Ctrl-D EOF) to interactive shells launched with `-i`, `TERM=xterm-256color`, and `PS1=/ # `.
- Polls container logs at 50 ms intervals with a final post-exit drain so fast command output is always delivered before the stream closes.

#### Container Lifecycle & Options (`DockerRoutes`, `DockerWriteRoutes`, `DockerJson`, `DockerWriteState`)
- **Create (`POST /containers/create`)**:
  - Returns HTTP `404` (`No such image: <ref>`) when the image is missing locally so `docker run` triggers standard Docker pull progress.
  - Parses `Entrypoint`, `Cmd`, `Env`, `Labels`, `WorkingDir`, `Tty`, `HostConfig.AutoRemove` (`--rm`), `HostConfig.Binds` (`-v`), `HostConfig.Mounts` (`--mount`), `HostConfig.PortBindings` (`-p`), `HostConfig.NetworkMode` (`--network`), and `NetworkingConfig.EndpointsConfig`.
- **Start / Stop / Kill / Restart / Rename / Remove / Resize**:
  - Coordinates `wait`/`attach` startup synchronization via `DockerWriteState` (`PENDING -> STARTING -> STARTED / FAILED`).
  - `POST /containers/{id}/wait` includes a short attach drain delay (`200ms`) before honoring `--rm` auto-removal so short-lived command output finishes streaming.
  - `POST /containers/{id}/resize` and `POST /exec/{id}/resize` return `200 OK` to satisfy interactive Docker CLI clients.
- **Inspect & Port (`GET /containers/{id}/json`)**:
  - Reports custom `Labels`, `WorkingDir`, `Entrypoint`, `NetworkMode`, `Mounts`, and exact `HostPort`/`HostIp` mappings (`PortBindings` / `NetworkSettings.Ports`) so `docker port` works accurately.
- **File Copy (`HEAD`/`GET`/`PUT /containers/{id}/archive`)**:
  - Encodes `X-Docker-Container-Path-Stat` (including Go `fs.FileMode` `ModeDir` flag `0x80000000`) and streams POSIX UStar tar archives via `DockerTarWriter` or extracts incoming tar archives into container rootfs via `TarExtractor`.
- **Image Commit (`POST /commit`)**:
  - Clones a container's rootfs into a new layered image directory and registers it under the requested `repo:tag` with a generated `sha256` digest.
- **Image Pull (`POST /images/create`)**:
  - Streams standard Docker CLI JSON progress lines (`Pulling from ...`, `Pulling fs layer`, `Downloading`, `Extracting`, `Pull complete`, `Digest: ...`, `Status: Downloaded newer image for ...`).

#### Networks & Volumes
- **Networks (`DockerNetworkRegistry`)**:
  - Supports `POST /networks/create`, `GET /networks`, `GET /networks/{id}`, `POST /networks/{id}/connect`, `POST /networks/{id}/disconnect`, and `DELETE /networks/{id}` alongside the built-in `host` network.
  - Containers share the Android host network stack under `proot` (`Proot: true` in `/info`), while logical bridge memberships are tracked for CLI/Compose/Portainer inspection.
- **Volumes**:
  - Supports `POST /volumes/create`, `GET /volumes`, `GET /volumes/{name}`, and `DELETE /volumes/{name}` backed by real sanitized directories under `engineDir/volumes/<name>`.

#### Dockerfile Build Engine (`DockerBuildEngine` & `DockerfileParser`)
- Implements `POST /build` by receiving the tar build context, extracting it via `TarExtractor`, and parsing/executing Dockerfile instructions sequentially inside `proot`:
  - `FROM`: Resolves or pulls base image and clones its rootfs + config (`ENV`, `WorkingDir`, `Cmd`).
  - `WORKDIR`: Updates working directory and creates directories in target rootfs.
  - `ENV` / `LABEL`: Persists environment variables and metadata labels.
  - `COPY` / `ADD`: Copies files and directories from build context into target rootfs.
  - `RUN`: Executes commands inside the target rootfs via `ProotRuntime` and `ContainerManager`, streaming stdout/stderr back as JSON `{"stream": ...}` lines.
  - `CMD` / `ENTRYPOINT` / `EXPOSE`: Writes final OCI image `config` JSON and registers requested `-t` tags in inventory.

### 4. Multi-Service Orchestration (Compose)
- Parses `docker-compose.yml` via `ComposeParser` (`kaml`).
- Resolves service dependency DAGs, named volumes (`NamedVolumes`), environment variables, and restart policies (`no`, `always`, `unless-stopped`, `on-failure`).

### 5. Web Console & Settings
- Embedded Ktor web console & authenticated REST API (`/api/v1/*`) secured with a user-configurable Bearer token.
- Audit logging (`RemoteAuditLog`) and persistent file diagnostics (`AppLogger` writing `filesDir/logs/app.log` with export support).
- Four built-in locales: English (default), Simplified Chinese (`zh`), Russian (`ru`), Japanese (`ja`).
