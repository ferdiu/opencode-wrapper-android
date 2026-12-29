# OpenCodeWrapper

Android companion app for a self-hosted [OpenCode](https://opencode.ai) server.
Keeps a background foreground-service connection (SSE) alive so agent
notifications (permission requests, questions, session completion) reach the
device even when the app is closed.

## Tech Stack

- Kotlin, Android Gradle Plugin (Gradle 9.x), minSdk 26, targetSdk 35
- ViewBinding (no Compose), AppCompat + Material Components
- Embedded, app-packaged Cronet 500.1.0 (+ cronet-okhttp 0.1.2) is the
  production HTTP/TLS transport for API probes, REST, and SSE
- OkHttp 5.5.1 provides `Request`/`Response` models and the `Call.Factory`
  contract; okhttp-sse parses the event stream over the Cronet SSE factory
- kotlinx-serialization-json for API payloads
- WorkManager as backup for reconnect nudges
- androidx.security-crypto for storing the auth token

## Project Layout

- `app/src/main/java/it/ferdiu/opencodewrapper/` — all Kotlin sources
  - `api/` — OpenCode REST/SSE clients and event models
  - `data/` — ServerProfile/ServerProfilesCodec/ServerProfileStore (multi-server profiles in EncryptedSharedPreferences, one active), ServerConfigStore (legacy facade → active profile)
  - `notifications/` — channels and routing of events to notifications
  - `service/` — OpenCodeEventService (foreground service), BootReceiver, ReconnectPolicy
  - `ui/` — MainActivity (server-switcher drawer + web view), SettingsActivity (server list), ServerEditActivity (add/edit form with username/password + advanced auth header)
  - `auto/` — Android Auto car-screen app (Car App Library): OpenCodeCarAppService/Session, navigation + readout/dictation/confirm screens, CarSpeaker (TTS), ProjectGrouper
- `app/src/main/res/` — layouts, drawables, values, launcher icon

## Build & Test

- Build: `export JAVA_HOME=/usr/lib/jvm/temurin-25-jdk; ./gradlew assembleDebug`
- Full check: `export JAVA_HOME=/usr/lib/jvm/temurin-25-jdk; ./gradlew build`
- Release is minified (ProGuard); keep keep-rules in `app/proguard-rules.pro` when adding reflection/serialization. Cronet's consumer rules already retain `NativeCronetProvider`/`NativeCronetProviderSentinel`; verify them in `app/build/outputs/mapping/release/` before touching ProGuard.
- Release APK is unsigned (`app-release-unsigned.apk`). A release-like device check can sign that APK with `~/.android/debug.keystore` (same debug cert, installs over debug without data loss) and must still be treated as a local test; real release signing/install is a manual gate.

## Networking & TLS

- `OpenCodeApp` initializes `OpenCodeCronet` before any API client; the
  process-wide `probe`, `rest`, and `sse` `Call.Factory` roles are reused across
  reconnects/profile switches (`OpenCodeApp.factories`). Tests inject explicit
  OkHttp-backed factories; production has no silent platform/Conscrypt fallback.
- Provider selection is strictly `CronetProvider.PROVIDER_NAME_APP_PACKAGED`.
  Never fall back to the platform/Java provider after a Cronet failure.
- API traffic never follows redirects: a 3xx probe is a configuration error,
  not V1 detection. Role timeouts live in `OpenCodeCronet`: probe 5s, REST 30s
  overall (45s read/15s write), SSE 15s startup deadline + 45s read watchdog
  with no overall body deadline. Cancellation cancels the underlying call
  immediately and must not reconnect.
- The production Traefik policy is TLS 1.3 with only `X25519MLKEM768`,
  `SecP256r1MLKEM768`, and `SecP384r1MLKEM1024`. Embedded Cronet 500.1.0
  supports `X25519MLKEM768`, which is mutually sufficient; no support is
  claimed for the other two groups. Stock Cronet still offers classical groups
  when a server permits them, so the client does not enforce PQ-only itself.
- Diagnostics must remain redaction-safe: `OpenCodeCronet` logs only provider
  and engine identifiers (`Cronet ready: provider=App-Packaged-Cronet-Provider ...`),
  never URLs, headers, or credentials.

### Physical PQ-only verification

1. Build/install and launch: `./gradlew clean assembleDebug`, `adb install -r app/build/outputs/apk/debug/app-debug.apk`, open the app.
2. Check `adb logcat -s OpenCodeCronet OpenCodeClientV2`: expect
   `provider=App-Packaged-Cronet-Provider providerVersion=155.0.8059.16` and
   `SSE connected: https://<server>/api/event (HTTP 200)`; the service
   notification should show `Connected` and stay connected past 15s.
3. Confirm the server is still PQ-only: `openssl s_client -connect <host>:443 -servername <host> -tls1_3 -groups X25519MLKEM768` succeeds while `-groups X25519` fails with a handshake alert. Never edit Traefik to accommodate the app.
4. Cleartext LAN profiles must keep working (`usesCleartextTraffic="true"`,
   e.g. an `http://` profile reaches `/api/info` and `/api/event` with the
   `Cronet/...` user agent).
5. In release checks verify the minified APK still logs the app-packaged
   provider and connects; release R8 must retain `NativeCronetProvider` and its
   `Context` constructor plus `NativeCronetProviderSentinel`.

## Conventions

- Package: `it.ferdiu.opencodewrapper` (applicationId matches).
- App display name: "OpenCode".
- App icon is derived from `opencode.svg` (repo root) — foreground vector + `#131010` background.
- `usesCleartextTraffic="true"` is intentional (self-hosted http:// LAN/Tailscale
  servers). Do not "fix" it silently; tighten only via network_security_config if needed.
- No compilation warnings are tolerated: after any change, build and clean up new warnings.
- Conventional commits (`feat:`, `fix:`, `chore:`, ...).

## Notes for Agents

- Reference files with relative paths from the project root.
- Execution may be sandboxed: if a command fails in a way that looks
  sandbox-related (not code-related), print the exact command and ask the user
  to run it and share the output.
- NEVER commit anything under `docs/superpowers`.
