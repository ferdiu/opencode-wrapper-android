# OpenCode Companion (Android)

<table align="center" style="border: none; border-collapse: collapse;">
  <tr>
    <td style="border: none;">
      <img src="res/opencode.svg" width="125">
    </td>
    <td style="border: none; padding: 0 12px; vertical-align: middle;">
      <strong>+</strong>
    </td>
    <td style="border: none;">
      <img src="res/android.svg" width="125">
    </td>
    <td style="border: none; padding: 0 12px; vertical-align: middle;">
      <strong>+</strong>
    </td>
    <td style="border: none;">
      <img src="res/android-auto.svg" width="125">
    </td>
  </tr>
</table>

A small, native Kotlin Android app that wraps the OpenCode web UI in a
WebView and adds a background foreground service that keeps a live OpenCode
event connection alive independently of the WebView, delivering native
Android notifications for things that actually need your attention
(permission requests, agent questions, session completion, session errors).
It also ships an **Android Auto** car app: browse sessions and projects,
have the last message read aloud, answer permission requests, and dictate
replies from the car screen.

## What this app is — and what it is not

**This app IS:**

- A thin native wrapper around the **real OpenCode web UI**, for people who
  like that UI and just want it on their phone.
- A **notification bridge**: a foreground service subscribes to your server's
  event stream and turns permission requests, agent questions, session
  completion, and errors into native Android notifications — even when the
  app is closed.
- An **Android Auto companion**: a driving-safe car-screen app (AndroidX Car
  App Library) with Sessions/Projects browsing, TTS readout of the last
  message, one-tap permission decisions, and dictated replies confirmed
  before sending.
- A deep-link launcher: tapping a notification opens the app straight into
  the relevant session in the WebView, using the web-UI route for the
  server's API generation (v1: `/{base64url(directory)}/session/{id}`;
  v2: `/server/{base64url(baseUrl)}/session/{id}`); the directory is learned
  from the event envelope.

**This app IS NOT:**

- A reimplementation of the OpenCode UI — no native session/message/diff
  views on the phone, by design (the car app has its own minimal,
  driving-safe screens; that's a separate surface, not a phone UI).
- A client with its own conversation storage — nothing is cached or synced;
  no offline mode.
- A full-featured mobile OpenCode client.

**Looking for something more feature-rich?** If you want a full native
client experience (session management, message rendering, diffs, etc.),
take a look at projects like [OpenChamber](https://github.com/btriapitsyn/openchamber)
instead. This app intentionally stays minimal: it's for those who really
like the OpenCode web UI and only want native notification support on top
of it.

## Android Auto

The same APK includes a car-screen app (AndroidX Car App Library). On the
car launcher it appears as "OpenCode" and offers two starting points:

- **Sessions** — main sessions across all your projects (sub-agent and
  archived sessions are filtered out), running sessions marked and floated
  to the top, each row badged with the project's colored initial like the
  web UI.
- **Projects** — one row per project, drilling into that project's sessions.

A session detail shows the last message with **Read** (TTS read-aloud),
**Reply** (dictation with live partial text, read back for confirmation
before anything is sent), and a full-text view. Sessions with a pending
permission request instead show the command with **Allow / Deny / Allow
always** — the same endpoint as the notification actions.

Notes:
- Top-level navigation uses a tab bar on hosts with car API 8+ and falls
  back to a two-entry menu on older hosts.
- Release builds validate the car host against an allow-list (the official
  Android Auto app); AAOS system hosts pass via their privileged permission.
  Debug builds accept any host (needed for the Desktop Head Unit).
- Voice dictation requests the microphone permission at runtime, from the
  car screen, the first time you reply.

### Making the car app visible on a real head unit

Android Auto's "Unknown sources" developer setting does **not** cover apps
built with the Car App Library — only media, messaging-notification, and
parked apps (see [ANDROID_AUTO.md](ANDROID_AUTO.md), section 3, for the
full story). A plain sideloaded install therefore shows only the
notification entry-point on a real car; the Sessions/Projects menu never
appears (it works fine in the Desktop Head Unit, which enforces nothing).

To get the full car UI on a real head unit, the app must look installed
from a trusted source. The free option is spoofing the installer field at
install time:

```
./gradlew assembleDebug
adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/
adb shell pm install -r -i com.android.vending /data/local/tmp/app-debug.apk
```

Verify on the phone under Settings → Apps → OpenCode: it should read "App
installed from Google Play Store". Caveats: this must be re-applied after
**every** install/update (a plain `adb install` or Android Studio run
resets the field), and reliability varies by Android version (14/15 are
stricter; tools like KingInstaller or root+LSPosed exist for those). The
official, future-proof route is Google Play Internal App Sharing (one-time
$25 Play Console account, no review) — also covered in ANDROID_AUTO.md.

### Responsible use

The car screens are designed to be hands-free and eyes-free: TTS readout,
voice dictation, and large one-tap permission buttons. The browsing menus
(Sessions/Projects lists, full-text message view) are provided **for
convenience when a passenger is with the driver** — not for the driver to
read or scroll while the vehicle is moving.

**Use this app responsibly and in compliance with your local distracted-
driving laws. I am not responsible for the way this app is used.**

## Affiliation

This is an independent, community project. It is **not built by the
OpenCode team and is not affiliated with or endorsed by OpenCode in any
way**. "OpenCode" in the app name refers solely to the self-hosted server
it connects to.

## Project layout

```
app/src/main/java/it/ferdiu/opencodewrapper/
  api/            OpenCodeClient abstraction + the two implementations
                  (OpenCodeClientV1 for OpenCode 1.x servers,
                  OpenCodeClientV2 for OpenCode 2.x servers) +
                  ApiVersionDetector (per-server probe + client factory) +
                  tolerant event parsing (OcEvent)
  service/        Foreground service, reconnect/backoff policy, boot receiver
  notifications/  Channels + event -> notification decision logic
  data/           Encrypted config storage (server URL, auth header)
  ui/             MainActivity (WebView) + SettingsActivity
  auto/           Android Auto car app (Car App Library): car service/session,
                  tab/menu navigation, session readout + permission variant,
                  dictation + confirm screens, TTS speaker
```

The `api/` package is the isolation boundary called for in the design brief:
**everything else in the app talks to `OpenCodeClient`, never to raw
endpoint paths.** If a future OpenCode release changes the wire protocol
again, only the client implementations (or a new `OpenCodeClientV3`)
should need to change.

## OpenCode 1 vs OpenCode 2 servers

The app supports both server generations, per server profile:

- **Detection.** On connect, the app probes `GET /api/info`. OpenCode 2.x
  answers 200 with a JSON body containing a `version` field; OpenCode 1.x
  has no `/api/…` routes at all (verified in the v1.19.5 source), so
  anything else means "not v2". The result is cached per server URL.
- **Per-server toggle.** Each server has a *"Legacy server (OpenCode v1
  API)"* switch (on by default, including for profiles saved before the
  toggle existed). On: the app falls back to the v1 protocol whenever the
  v2 probe fails. Off: the app strictly requires v2 and reports
  *"Server is not an OpenCode 2.x server"* instead of silently downgrading.
- **Auth on v2.** OpenCode 2.x serves HTTP Basic auth with username
  `opencode` and the password from `OPENCODE_PASSWORD`. The app's existing
  username/password fields (and the raw auth-header setting) produce
  `Authorization: Basic base64(opencode:password)` and work unchanged for
  both generations.
- **v2 wire protocol** (verified against upstream tag v2.2.5):
  `GET /api/event` SSE stream of flat events
  `{id, created, type, location?, data}`; `GET /api/session` (+`{id}`,
  `/active`, `/{id}/message`); `POST /api/session/{id}/prompt` with
  `{text}`; permission replies via
  `POST /api/session/{id}/permission/{requestID}/reply` (`{decision}`), with
  v1 "questions" generalized into "forms" (`POST …/form/{formID}/reply` with
  `{answer: {fieldKey: value}}`); projects list `GET /api/project` (the v1
  `worktree` field is now `canonical`).
- **Deep links** follow the server's web app: v1
  `/{base64url(directory)}/session/{id}`, v2
  `/server/{base64url(baseUrl)}/session/{id}` (the v2 route encodes the
  server's own base URL, not the project directory).

Future work: the v2 pairing-link flow (`opencode pair` /
`/auth/connect/{code}` QR sign-in) is not implemented; username/password
and raw-header auth cover both generations for now. Multi-question forms
are also only partially supported: the app answers the first question
field only, so a form with several questions will be rejected (400) by
the server.

## What I verified against the actual v1.18.18–v1.19.5 source, and what I had to assume

I inspected the `anomalyco/opencode` repository (the project moved from
`sst/opencode` to `anomalyco/opencode` on GitHub) at the `v1.18.18` and
`v1.19.5` tags — including the SSE route handlers
(`server/routes/instance/httpapi/handlers/{event,global}.ts`) — and the
generated v2 SDK types (`packages/sdk/js/src/v2/gen/types.gen.ts`), rather
than assuming the protocol from memory or from older OpenCode versions.
**Every route handler the app depends on (`session`, `permission`,
`question`, `project`, `event`) is byte-identical between v1.18.18 and
v1.19.5**, as is the web-app `utils/session-route.ts` deep-link helper; the
only v1.19.5 differences are in the `upgrade` endpoint, PTY ticket
middleware, and an added error-mapping case — none of which the app uses.
The OpenCode 2.x contract was verified against upstream tag `v2.2.5`
(packages/protocol + packages/schema). Here's what's confirmed vs. what's
a documented best guess:

**Confirmed:**
- `GET /global/health` — liveness/version check.
- `GET /global/event` — root-scoped SSE stream fed by the server's
  `GlobalBus`, forwarding events from **all** project instances. **This is
  the endpoint the app subscribes to.** The instance-scoped `GET /event`
  silently filters events server-side to a single instance directory
  (`event.location?.directory === instance.directory`, resolved from a
  `directory` query param), so without a directory the stream delivers only
  `server.connected`/heartbeats and no session events at all.
- Global-stream payloads arrive wrapped in an envelope
  (`{"directory": ..., "payload": {"id", "type", "properties"}}`), which
  `OcEventParser` unwraps.
- The event payloads themselves use the v2 schema:
  `permission.asked` → `properties = {id, sessionID, permission, patterns, ...}`;
  `question.asked` → `properties = {id, sessionID, questions: [{question, header, options, ...}]}`;
  `session.status` → `properties = {sessionID, status: {type: idle|busy|retry, ...}}`.
  Anything unrecognized becomes a harmless `Unknown` event instead of
  breaking the connection. **If a future server version changes this, the
  one file to fix is `api/OcEvent.kt`.**
- `GET /session`, `GET /session/status`, `GET /session/{id}` — session
  listing/status/detail, used for the app's minimal persisted-state needs
  and reconnect recovery.
- **Web-UI deep links**: session pages live at
  `/{base64url(directory)}/session/{id}` (URL-safe base64, no padding) per
  the web app router (`packages/app/src/app.tsx`,
  `utils/session-route.ts#legacySessionHref`).

**Explicitly *not* verified / best-effort, called out in code comments:**
- **Durable replay/cursor endpoint.** I could not find a documented,
  stable "durable event log with a replay cursor" distinct from session
  status/detail. So reconnect recovery here is: reconnect the SSE stream,
  re-fetch `/session/status` to detect any idle/busy/error transition that
  happened while disconnected, and re-list pending permissions
  (`/permission`, `/api/session/{id}/permission`) and questions/forms
  (`/question`, `/api/session/{id}/form`, pending-only by server contract) so
  missed "needs your input" notifications still appear — not true
  event-log replay. If a future OpenCode release adds an explicit
  cursor/replay endpoint, only
  `OpenCodeClient.getSessionSnapshot`/`listActiveSessions`/`listPending*` and
  the recovery pass in `OpenCodeEventService` need to change.
- **Server-level auth.** OpenCode's HTTP server doesn't document a built-in
  bearer-auth scheme for v1.18.18 — the `/auth/{providerID}` endpoints
  configure *LLM provider* credentials, not access to the OpenCode server
  itself. Server access control is normally handled by whatever reverse
  proxy sits in front of `opencode serve`. So the app just attaches
  whatever raw header value you type into Settings (accepts either
  `HeaderName: value` or a bare value, which defaults to `Authorization`)
  on every request, rather than assuming one specific scheme.
- ~~Web app deep-link routing~~ — **now verified** (moved to "Confirmed"
  above): session pages are `/{base64url(directory)}/session/{id}`.

## Background execution notes

- The service is declared with `foregroundServiceType="specialUse"`, with
  the required `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` justification string in
  the manifest. `dataSync` was considered but rejected: this is an
  indefinite, always-on connection, not a bounded sync task, and Android
  restricts `dataSync` foreground services to bounded runtimes (with OS
  enforcement in newer versions) which doesn't fit here.
- Reconnects use exponential backoff with jitter (`ReconnectPolicy`),
  capped at 60s, so a server restart doesn't get hammered by every client
  reconnecting in lockstep. The backoff is cleared only after a connection
  stays up for 30 s (two v2 heartbeats) and steps one level back after a
  shorter connection that still delivered events — so a proxy recycling
  streams just under the threshold can't drift into long notification
  blackouts, while a pure accept-then-drop cycle still backs off.
- The SSE stream is never read with an infinite timeout. Both server
  generations send keepalive bytes (`server.heartbeat` every 10 s on v1, a
  `: heartbeat` SSE comment every 15 s on v2), so the clients use a 45 s
  read timeout (`SSE_READ_TIMEOUT_MS`). A half-open connection (server
  restart/upgrade, reverse-proxy or Tailscale flap) therefore fails within
  ~45 s and the service reconnects, instead of hanging silently until the
  app is restarted. The foreground notification shows the real state
  (connecting / connected / reconnecting / offline) and is no longer reset
  to "Connecting…" by every activity resume.
- The app asks the user to exempt it from battery optimization (a system
  dialog, not silently granted) since Doze can otherwise suspend the
  service's network access.
- `BootReceiver` restarts the service after a reboot if a server is already
  configured, so notifications keep working without having to reopen the
  app.

## Explicitly out of scope (per the design brief)

- No local database or cached copy of conversation content — only the
  server URL, optional auth header, and last-opened session id are
  persisted (in `EncryptedSharedPreferences`).
- No custom/native UI for sessions, messages, or diffs — that's what the
  WebView + the real OpenCode web app are for.
- No offline mode.

## Building

Standard Gradle Android project targeting `compileSdk 37`, `minSdk 26`
(foreground service types and notification channels both need API 26+).

Easiest path: open the project root in Android Studio and let it sync, then
Run. From the command line:

```
./gradlew assembleDebug
```

Then open Settings in the app and point it at your OpenCode server
(e.g. `http://192.168.1.10:4096` for a LAN server, or your public
HTTPS URL).
