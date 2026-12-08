# Port OS for Android TV

An Android TV / Google TV app that turns a television into a Port OS device. Once paired with a Port OS
account, an agent (or you, through the website, CLI or MCP) can tell the TV to play a YouTube video or a
Spotify link, play an audio clip from a URL, put a text notification on screen, change the volume, pause, skip,
and ask what is playing, with no extra hub in the house.

```
"play the latest All-In podcast on the TV"
  agent ──► YouTube plugin (find video) ──► Android TV plugin ──FCM──► this app ──► YouTube app
                                                   ▲                       │
                                                   └──── state reports ────┘  (now playing, volume)
```

- **Supported TVs:** Google TV and Android TV devices with Google Play Services (Android 8.0 / API 26+).
  Fire TV and other TVs without Play Services are not supported; delivery is Firebase Cloud Messaging only.
- **Reference device:** TCL Google TV.
- **Cloud side:** the Port OS Android TV plugin, which pushes commands to the app and reads its reports.
- **Download:** the newest signed APK is always
  [portos-android-tv.apk](https://github.com/portpowered/portos-android-tv/releases/latest/download/portos-android-tv.apk)
  from the [latest release](https://github.com/portpowered/portos-android-tv/releases/latest). Setup steps:
  [Connect an Android TV](https://portoperatingsystem.com/docs/user-guides/android-tv/).

This repository is the app's only home. Its contract with Port OS is the public HTTP API, the FCM message format
and the state report format documented below; the cloud-side Android TV plugin lives with the Port OS server and
must keep accepting the reports of app versions still installed on TVs.

## Quick start

| You want to… | Run |
| --- | --- |
| Build a debug APK | `make` |
| Run every lint gate | `make lint` |
| Run unit tests | `make test` |
| Run tests on an emulator or TV | `make test-device` |
| Install on the connected TV/emulator | `make install` |
| Grant the one-time TV permissions | `make setup-tv` |
| Publish a release APK | `make deploy` |

Requirements: JDK 17–21 (`JAVA_HOME`; the Makefile prefers a scoop `temurin21-jdk` if present), the Android
SDK (`ANDROID_HOME`, default `%LOCALAPPDATA%\Android\Sdk`) and `adb`. Gradle comes from the wrapper.

## Installing on a TV (one time)

The app is sideloaded during alpha. Android blocks apps from opening other apps from the background unless
they hold the *display over other apps* permission, which Google TV has no settings screen for, so one
`adb` step is part of setup. The same step grants notification access, which lets the app see what is playing, and
switches on the accessibility service, which presses remote buttons and captures the screen.

1. On the TV: **Settings → System → About**, select **Android TV OS build** seven times to unlock developer options.
2. **Settings → System → Developer options**: turn on **USB debugging** and **Wireless debugging**.
3. On a computer on the same network: `adb connect <tv-ip>:5555` (or `adb pair` for wireless debugging) and
   accept the prompt on the TV.
4. `make install setup-tv ADB_SERIAL=<tv-ip>:5555`
5. Open **Port OS** on the TV, then approve the code it shows at the Port OS website (or scan the QR code).

`make setup-tv` runs:

```bash
adb shell appops set com.portoperatingsystem.tv SYSTEM_ALERT_WINDOW allow
adb shell cmd notification allow_listener com.portoperatingsystem.tv/com.portoperatingsystem.tv.state.MediaSessionListener
bash scripts/enable-accessibility.sh com.portoperatingsystem.tv
```

The last line is these two `adb` commands, with the service appended to whatever accessibility services are already
enabled (never replacing them):

```bash
adb shell settings put secure enabled_accessibility_services com.portoperatingsystem.tv/com.portoperatingsystem.tv.control.PortOsAccessibilityService
adb shell settings put secure accessibility_enabled 1
```

If the TV already has an accessibility service, read the current value with
`adb shell settings get secure enabled_accessibility_services` and append the Port OS service after a `:`.
The app's status screen and its connectivity report say when the service is not enabled.

### Optional: local adb input (taps and arrow keys)

Some TVs, such as the TCL Google TV on Android 12, declare no touchscreen (not even `faketouch`), and Android silently
drops accessibility gestures on such a device. Below Android 13 the arrow keys and Select only work in apps that
expose accessibility focus, which YouTube does not. If you want taps and the arrow keys to work there, let the app use
the TV's own adb daemon:

1. On the TV, in **Developer options**, keep **USB debugging** on and make sure network debugging is on: the TV's adb
   daemon must listen on TCP port 5555 (`adb connect <tv-ip>:5555` from a computer works). The app connects to
   `127.0.0.1:5555`. Android's TLS "wireless debugging" port is not supported.
2. The app generates its own adb key the first time it finds the port open, so shortly after it starts the TV shows
   **Allow USB debugging?** for it. Choose **Always allow from this computer** and **Allow**. That is the whole opt-in;
   there is no setting in the app.
3. Within about fifteen minutes (the next state report; sooner after a command) the app tells Port OS that taps and
   the arrow keys now work, and the next route discovery adds `touch-input` and the arrow keys to the TV.

It is strictly optional. If network debugging is off, or you decline the prompt, nothing changes: the app uses the
accessibility service, and a tap on a TV with no touch input is reported as failed in the log
(`TAP_NEEDS_TOUCH_OR_ADB`) instead of being silently dropped. The app never nags: a TV with the port closed is
re-checked every 15 minutes without any visible effect, and a key you have not allowed is re-offered at most every six
hours.

Security: ADB grants broad control of the TV (it can install apps, read the screen and inject any input). The app only
runs `input tap` and `input keyevent` and only talks to its own TV over loopback, but while network debugging is on,
any computer on your network that you have allowed can use it. The app's private key never leaves the TV (it is kept
in the app's private, non-backed-up storage); the prompt shows its fingerprint. Revoke it any time in
**Developer options -> Revoke USB debugging authorizations**, or turn network debugging off.

## How it works

1. **Pairing.** On first launch the app creates a P-256 key in the Android Keystore and starts the OAuth
   device-code flow against Port OS, showing the user code and a QR code. When you approve it, the app
   receives a user token (DPoP-bound refresh) and establishes an Android TV plugin installation, submitting
   its FCM registration token, device id, name and model. The TV becomes an endpoint in your account.
2. **Commands (cloud → TV).** The plugin sends an FCM data message per Port OS command. The app's
   `FirebaseMessagingService` decodes it and runs it: play a `portos-media://` URI through the right app's
   deep link, play/pause/stop/next/previous through media keys (through the app's own session controller when
   `PlaybackService` is the session in use), volume and mute through `AudioManager`. Two commands
   run inside the app itself:
   - **Text notification** (`notification/notification-trigger`, `triggerType` `IMMEDIATE` only). `NotificationActivity`
     is started through the same background-launch path as a deep link (`SYSTEM_ALERT_WINDOW`). It is a translucent
     window with a large card (title and body), so video behind it keeps playing. It closes after 15 seconds
     (30 seconds when `priority` is `HIGH` or `URGENT`) or when Back is pressed; a second notification replaces the
     first and restarts the timer.
   - **Play audio by URI** (`media-player/play-uri`, public HTTPS, `FILE` only, optional `title` and
     `offsetInMilliseconds`). `PlaybackService` is a Media3 `MediaSessionService` around an ExoPlayer; Media3 keeps it
     in the foreground (`mediaPlayback`) with a playback notification while audio plays. Because it owns a media
     session, `MediaSessionListener` state reports and volume treat it like any other player; transport commands
     reach it through its `MediaController`, because a media key the app dispatches itself never reaches its own session. It stops
     itself when the clip ends, fails, or is stopped. Live streams and transcoding are not supported.
   - **Play a video or audio file** (`media-player/play-video`, `media-player/play-audio`). The plugin publishes the
     caller's bytes at a short-lived public HTTPS URL and sends only that URL (an FCM message is limited to 4 KB), so
     `PlaybackService` downloads the file once with OkHttp, off the main thread, into `cacheDir/media/<uuid>.<ext>`
     and plays the local copy: a loop never fetches again, and the link may expire (at most ten minutes) once the
     download is done. `loop: true` sets `REPEAT_MODE_ONE`. A new request replaces the current item and deletes the
     previous file; stopping the service deletes them all. A failed download is logged and the service stops. Starting
     file playback, and `play-uri`, opens `PlayerActivity`: a full-screen Media3 `PlayerView` on the service's player
     with nothing over the media: the standard controls (play and pause, seek bar, position and duration) show only
     after a remote key, for 5 seconds, and audio plays on a plain background. It closes itself when the player goes idle or ends, so the stop key returns to the previous app, and
     Back stops playback and closes it. The same background-launch check as `play-uri` applies.
   - **Show a slideshow** (`media-player/show-images`, `add-images`, `remove-images`). The plugin publishes each
     image and sends the links in parts (`part: {set, index, count}`), as many per push as fit 4 KB; `ImageParts`
     collects the parts of a set, in any order, and the app acts once it holds them all. `PlaybackService` downloads
     every image first (state LOADING), then plays them as Media3 image items (`setImageDurationMs`,
     `secondsPerImage`) in `PlayerActivity`, each titled with the slideshow `title`. `loop: true` sets
     `REPEAT_MODE_ALL`; without it the player pauses at the end of the last image, which stays on screen. `next`,
     `previous`, `pause`, `play` and `stop` work as on any playlist. `add-images` downloads its images and inserts them
     before the 1-based `position` (default: after the last); `remove-images` drops the 1-based `positions` and their
     files, and removing all ends the slideshow. Either is ignored, and logged, when no slideshow shows, a position is
     past the end, an add would pass 30 images or a download fails. Only `show-images` needs the background-launch
     check.
   - **Seek and skip** (`media-player/seek`, `skip-forward`, `skip-backward`, `start-over`). They go to the session
     `StateReporter` would report (the one playing, else loading, else paused: `mostRelevant`) through its
     `MediaController.TransportControls.seekTo`, not through media keys. `seek` jumps to `positionMilliseconds`; a skip
     seeks `deltaPositionMilliseconds` (required, greater than 0) from the position the session reports now, advanced
     to this moment while playing; `start-over` is `seekTo(0)`. A position outside the item is moved to 0 or to the
     item's length when the session reports one. Android ignores `seekTo` unless the session advertises
     `ACTION_SEEK_TO` (256) in its playback state actions, so a session without it fails with `SEEK_NOT_SUPPORTED`
     instead of reporting success; no session fails with `NO_MEDIA_SESSION`, no notification-listener access with
     `MEDIA_ACCESS_NOT_ALLOWED`, and a skip from a session with no position with `POSITION_UNKNOWN`. YouTube TV
     advertises actions=382 (pause, play, rewind, previous, next, fast forward and seek) and Spotify's TV session
     advertises seek, so both work; an app that does not advertise seek fails as above.
   - **Open an app** (`application-launcher/launch-application`, `catalogVendorId` 0 and an Android package as
     `applicationId`). The app uses `getLeanbackLaunchIntentForPackage`, falling back to `getLaunchIntentForPackage`,
     and starts it in a new task through the same `SYSTEM_ALERT_WINDOW` background-launch check as `play-media`
     (`BACKGROUND_LAUNCH_NOT_ALLOWED` without `make setup-tv`). A package that is not installed or has no launcher
     activity fails with `APP_NOT_LAUNCHABLE`. Every report carries `reports.applications`, the packages with a
     Leanback or regular launcher activity, which is the interface's `application-list`. Android 11 hides other
     apps unless the manifest's `<queries>` names them, so the manifest declares the two launcher intents
     (MAIN with LEANBACK_LAUNCHER and with LAUNCHER) in addition to the YouTube and Spotify packages.
   - **Remote buttons** (`keypad-input/send-key`: UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, PLAY, PAUSE). PLAY and PAUSE
     use the media-key path above. The rest go through `PortOsAccessibilityService`: BACK and HOME are global
     actions, and the D-pad keys use `GLOBAL_ACTION_DPAD_*` on Android 13 and later. Before that, Select clicks the
     focused node and the arrows move focus with `focusSearch`. Pressing SELECT dismisses YouTube's "Who's watching?"
     picker. Without the service the key fails with `ACCESSIBILITY_NOT_ENABLED`. Below Android 13, when local adb is
     available (see above), the arrows and SELECT are `input keyevent` instead, which needs no focused node and no
     accessibility service; when it is not and no node has focus, the key fails with `KEY_NEEDS_FOCUS`.
   - **Touch tap** (`touch-input/tap`, `x` and `y` as fractions from 0 to 1 of the screen, 0,0 top-left). Below Android
     13 SELECT can only click a focused accessibility node, and YouTube exposes none, so an agent takes a snapshot,
     finds the target in it and taps there. With local adb the app runs `input tap x y` at the real display pixel.
     Otherwise, and only on a TV that declares `touchscreen` or `faketouch`, `PortOsAccessibilityService` performs a
     50 ms stroke with
     `dispatchGesture` at the fraction of the real display size (not the snapshot size), which needs
     `android:canPerformGestures="true"` in the service config. A TV that enabled the service before app 0.4.0 must
     turn it off and on again (`make setup-tv`) for Android to grant the new capability. The tap waits for Android's
     gesture callback, so a cancelled gesture fails with `TAP_CANCELLED`; a TV with no touch input and no adb fails with
     `TAP_NEEDS_TOUCH_OR_ADB`; without the service the tap fails with `ACCESSIBILITY_NOT_ENABLED`. Failures are
     logged on the TV (`PortOsCommand`); FCM is one-way, so Port OS does not see them.
   - **Screen capture** (`snapshot/get-snapshot`). FCM is one-way, so the app answers through `POST /messages`: the same
     service takes a screenshot (`takeScreenshot`, Android 11 and later), shrinks it to a JPEG of at most 4 MiB,
     starting at the full width (up to 3840 px, a whole 4K frame) at quality 85 and stepping down (the message
     endpoint accepts 8 MiB bodies), and posts it as a message, tagged with the request's message id.
     The plugin turns it into the `get-snapshot-response` that the waiting caller receives. If the service is
     off or nothing fits the limit, no answer is posted and the caller times out after its reply window.
3. **State (TV → cloud).** The app watches active media sessions and the volume, and posts attribute reports
   (now playing, playback state, volume, mute, connectivity) to `POST /messages`, authenticated with the
   user's access token. A heartbeat every 15 minutes (WorkManager's minimum) keeps connectivity fresh. Each report also says which
   input the TV can deliver (`reports.input`: `touch`, `directionalKeys`), so the plugin only declares `touch-input`
   and the arrow keys on a route when they can work: touch needs a touch feature or local adb, the arrows need
   Android 13 or local adb.
   key. While a session is PLAYING it also reports every minute (`PlayingReports`) so `positionMs` stays close, and a
   heartbeat every 15 minutes (WorkManager's minimum) keeps connectivity fresh. A forced attribute query arrives as a
   `control-routes-provider/report-attributes` push: the app samples the TV, waits out any command that ran in the last
   1.2 seconds, and posts an ordinary report with `requestId` set to the push's message id, which completes the
   host's waiting call. It picks the session that is PLAYING (then buffering, then paused) rather than the first one
   Android lists, because an idle app's session is often listed ahead of the one playing.

### FCM message format (v1)

All values are strings, as FCM data messages require.

| Key | Meaning |
| --- | --- |
| `v` | Protocol version, `1` |
| `id` | Port OS message id, echoed in logs and reports |
| `type` | Canonical Port OS message type, for example `port1/systems/zero/capability-interfaces/media-player/play-media` |
| `body` | The canonical message body as JSON |

Unknown versions and types are ignored and logged; the app never guesses.

The files commands carry a URL, never the bytes:

| `type` (under `port1/systems/zero/capability-interfaces/`) | `body` |
| --- | --- |
| `media-player/play-video` | `{"video":{"url":"https://...","mimeType":"video/mp4","expiresAt":"<RFC 3339>"},"loop":true,"title":"Dance"}` |
| `media-player/play-audio` | `{"audio":{"url":"https://...","mimeType":"audio/mpeg","expiresAt":"<RFC 3339>"}}` |
| `media-player/show-images` | `{"part":{"set":"<id>","index":0,"count":2},"images":[{"url":"https://...","mimeType":"image/jpeg","expiresAt":"<RFC 3339>"}],"title":"Beach week","secondsPerImage":8,"loop":false}` |
| `media-player/add-images` | `{"part":{"set":"<id>","index":0,"count":1},"images":[...],"position":3}` |
| `media-player/remove-images` | `{"positions":[2,5]}` |

`url` must be public HTTPS (a host, no credentials). A video's `mimeType` must be `video/mp4`; an audio file's must
start with `audio/`. `loop` is optional and defaults to `false` (video only; audio never loops). `expiresAt` is for the
sender's bookkeeping; the app downloads immediately and does not read it. `title` is optional on both and becomes the
media session title, so the state report's `nowPlaying.name` says which file plays. Playback reads `LOADING` while
the file downloads, then `PLAYING`; a `pause` in that window starts the file paused at 0. Anything else is rejected as an invalid
message. `SUCCEEDED` on the cloud side means the push was delivered, not that the TV is playing.

`play-video`, `play-audio`, `show-images`, `add-images` and `remove-images` are answered: the Port OS caller waits
(up to 60 s) for the TV to say what happened, and the app posts one state report with an `outcome` claim (see State
report format). A slideshow answers once the whole set acted, under the message id (the part `set`).

A slideshow push names its place in the set: `index` (0-based) of `count` parts (1 to 30), all with the same `set`
and message id; every part repeats `title`, `secondsPerImage` and `loop`. `images` is 1 to 30 entries of `image/jpeg`,
`image/png` or `image/webp`; `secondsPerImage` is 2 to 60 (default 8); `position` and `positions` are 1 to 30, and
`positions` holds distinct values.

### State report format

`POST {apiBase}/messages` with `Authorization: Bearer <access token>` and an `Idempotency-Key` header. The body is a
message addressed to this TV's route (the device id), with the report in its payload. Fields:

```json
{
  "iat": 1761990000,
  "sampledAtMs": 1761990000123,
  "jti": "5b0c…",
  "requestId": "<message id; only on a report that answers report-attributes>",
  "reports": {
    "playbackState": "PLAYING",
    "nowPlaying": { "active": true, "app": "com.google.android.youtube.tv", "provider": "YOUTUBE", "mediaId": "portos-media://portoperatingsystem.com/youtube/video/video/dQw4w9WgXcQ", "name": "…", "artist": "…", "positionMs": 1234, "queuePosition": 4, "queueLength": 20 },
    "volume": 40,
    "muted": false,
    "connectivity": { "backgroundLaunchAllowed": true, "mediaAccessAllowed": true }
  }
}
```

`provider` and `mediaId` are sent only when the session's metadata proves them (`MediaIdentity`: the package names the
provider; `METADATA_KEY_MEDIA_ID`, `METADATA_KEY_MEDIA_URI` and the description's id/uri give a `spotify:track:` URI,
an open.spotify.com URL, an 11 character YouTube video id or a watch URL), never guessed. `positionMs` is the session's
position advanced by the time since Android last updated it, at the playback speed. `queuePosition` (1-based) and
`queueLength` place the session's active queue item in its queue, such as image 4 of a 20-image slideshow; both are
omitted when the session publishes no queue.
`playbackState` and `nowPlaying` are omitted when unknown (no media session, or media access not granted);
the plugin treats missing values as unknown. `iat` and `sampledAtMs` (when the state was read, in milliseconds) must be within five minutes and `jti` is single use.
The plugin stamps every attribute with `sampledAtMs`: the host refuses a different value at the same sample time, so a whole-second stamp collides when the TV reports twice in a second.
`connectivity.accessibilityEnabled` says whether the accessibility service is switched on; the plugin logs a
warning when it is false and older apps simply omit it.

#### Outcome of a media command

After `play-video`, `play-audio`, `show-images`, `add-images` or `remove-images` the app posts one report exactly
like the answer to `report-attributes` (same message, `requestId` = the command's message id, the usual `reports` read
after the change, so `nowPlaying.queuePosition`, `queueLength`, `name` and `playbackState` are the new state) plus an
`outcome` claim. Each command id is answered once.

```json
{ "iat": 1761990000, "sampledAtMs": 1761990000123, "jti": "…", "requestId": "<command message id>", "reports": { "…": "…" },
  "outcome": { "secondsPerImage": 8, "loop": false } }
{ "…": "…", "outcome": { "failure": { "code": "NO_SLIDESHOW", "message": "no slideshow is showing" } } }
```

On success `outcome` holds `secondsPerImage` (slideshows only) and `loop` (slideshows, `play-video`, `play-audio`).
Otherwise `outcome.failure` holds a `code` and a short human `message`; the report still carries the state:

| `code` | When |
| --- | --- |
| `NO_SLIDESHOW` | `add-images` or `remove-images` while no slideshow shows |
| `TOO_MANY_IMAGES` | `add-images` would take the slideshow past 30 images |
| `POSITION_OUT_OF_RANGE` | `remove-images` names a position past the end; the message gives the position and the length |
| `DOWNLOAD_FAILED` | a file or image download failed; the message names the image (1-based) |
| `PLAYBACK_FAILED` | the player failed on the first item before it showed, or the app could not start playback (message says why) |
| `REPLACED` | a newer command replaced this one before it took effect (for example a second `show-images` while the first downloads) |

When it is sent: `show-images`, `play-video` and `play-audio` answer when the first item is ready on screen (after all
downloads), or fail on a download or player error; `add-images` and `remove-images` answer as soon as the images are
inserted or removed (or refused). The report waits up to 3 s for the media session to show the new queue length, since
Android publishes a Media3 change a moment late, and is retried up to three times when delivery fails. A command that
never reaches the TV or whose answer is lost is the caller's timeout; nothing is answered twice.

Previous: the app's player always steps back a whole item (a slideshow goes to the previous image whatever the time
spent on this one); a single video or audio file has no previous item, so previous restarts it.

A screenshot answer uses the same envelope with a `snapshot` claim instead of `reports`:

```json
{
  "iat": 1761990000,
  "jti": "9f2c…",
  "snapshot": { "requestId": "<message id of the get-snapshot push>", "width": 1280, "height": 720, "data": "<base64 JPEG>" }
}
```

The plugin accepts only a JPEG of at most 524,288 bytes whose `requestId` matches a request it pushed in the last
60 seconds, and answers each request once.

## Generative UI

Port OS (or an agent) can put a screen on the TV. The app keeps a WebSocket to the device gateway
(`GET {GATEWAY_URL}/devices/{authLinkId}?surfaceId=&showId=&lastSequence=`, access token as the bearer) and receives
`show-surface`, `update-surface`, `close-surface` and `get-surface` messages carrying A2UI v1.0 components. The app
registers its display capability (size, density, supported components) when it connects.

- **Parsing.** `androidx.a2ui` is not used (its published artifact does not fit this app's minSdk and Compose
  versions), so `surface/a2ui/` parses with kotlinx.serialization: flat component lists and absolute `{"@path"}`
  bindings (no templates, no relative paths).
- **Rendering.** `surface/render/` is our own Compose for TV renderer for Text, Image, Icon, Row, Column, List, Card,
  Divider and Timer. Every color, length and type size comes from `PortosTokens`; detekt's `ForbiddenImport` bans
  `Color`, `dp`, `sp` and `em` literals there.
- **Ordering.** Each surface has a sequence. The TV applies only `last + 1`, ignores duplicates and holds an
  out-of-order message for 5 seconds, then reconnects with `lastSequence` so the gateway replays the gap. The held
  surface is in memory only.
- **Replies.** A `get-surface` is answered with a `get-surface-response` message on `POST /messages`, copying
  `context.correlationToken`. The reply carries the TV's IANA `timeZone` (since 0.9.3), so an agent can turn
  "at 7 pm" into a Timer's UTC `endsAt`; the backend accepts the field before an app that sends it is installed.
  Nothing is sent back over the WebSocket except `pong`.
- **Timer end time.** `showEndTime: true` (off by default) adds "Ends 7:00 PM" under a countdown, in the TV's
  zone; it is gone once the countdown is done.
- **Pairing.** When the token cannot be refreshed the connector stops and the status screen shows "pair again".
- **Tokens.** `make sync-tokens` copies the website's generated `PortosTokens.kt` from a monorepo checkout
  (`MONOREPO=/path`) and records its commit and SHA-256 in the header. `TokensTest` fails if the vendored file was
  edited by hand.

## RTC viewer (live WebRTC video)

The `rtc-viewer` capability shows a live WebRTC session full screen (for example a camera). The TV knows nothing
about the source: it takes a full SDP offer, answers it, plays video (hardware H.264) and audio (Opus), and holds a
Port OS message request open for as long as the view lasts. Design: `docs/design/2026-12-05-rtc-viewer.md` in the
Port OS monorepo. Sizes: the WebRTC library adds about 18 MB of native code, so the app ships `armeabi-v7a` and
`arm64-v8a` only.

**Plugin to app**, a device-gateway frame (`now` delivery) in the namespace
`port1/systems/zero/capability-interfaces/rtc-viewer`, handled next to the generative-UI frames:

```json
{ "header": { "namespace": "port1/systems/zero/capability-interfaces/rtc-viewer", "name": "view-session-with-offer",
              "version": "1.0", "id": "<command id>" },
  "target": { "type": "ROUTE", "value": "<device id>" },
  "payload": { "viewId": "…", "offer": { "format": "SDP", "value": "v=0…" },
               "sessionLease": { "messageRequest": "<message request id>" }, "title": "Front door", "maxDuration": 3600 } }
```

`viewId` is 1 to 64 characters; `title` and `maxDuration` (1 to 3600 seconds, default 3600) are optional.
`sessionLease` is optional too: a Port OS session (a shared camera) sends one and the app holds it, while any other
WebRTC peer (an agent on a computer, say) sends none and the view lasts until it ends another way. A `sessionLease`
that is sent must carry `messageRequest`.
**The TV makes the offer** (from 0.12.0, `reports.viewer.viewerOffer`). Three more frames, same envelope; the first two
need `header.id`:

| Frame | Payload |
| --- | --- |
| `view-session-for-answer` | `{"viewId", "dataChannels"?: [{"label", "id"}], "title"?, "maxDuration"?}`: 0 to 4 channels with unique labels (1 to 64 characters) and unique ids (0 to 1023) |
| `complete-viewing-with-answer` | `{"viewId", "answer": {"format": "SDP", "value": {"sdp": "…"}}}` |
| `send-viewing-data` | `{"viewId", "channel", "data"}`: text of at most 16384 characters; no reply, ever |

The TV creates a unified-plan peer connection (no ICE servers, gather once) with a receive-only video and a
receive-only audio transceiver, H.264 first in the video codec preferences (`RtpTransceiver.setCodecPreferences`, in the
library since 1.3.10), and one data channel per `dataChannels` entry (`ordered`, `negotiated`, the given `id` and
`label`). It replies `viewing-offer-generated` (`{"viewId", "offer": {"format": "SDP", "value": "…"}}`, every
candidate inline, correlated with the command) when gathering completes. The offered view waits 35 s for the answer;
without one it ends with `viewing-ended` `NO_ANSWER`. `complete-viewing-with-answer` for a view that is not an offered
view of that id waiting for an answer, an answer WebRTC refuses, or a malformed payload gets `view-session-failed`
`ANSWER_REJECTED`; otherwise `viewing-answer-accepted` (`{"viewId"}`, correlated with the answer command) follows, the
viewer screen comes forward, and the view behaves like an answered one (`CONNECTING` until media, then `PLAYING`; no
media for 15 s after connecting, `maxDuration`, Back/Home and `stop-viewing` end it). `send-viewing-data` sends `data`
as one UTF-8 text message when the current view has that `viewId` and its channel labelled `channel` is open, and
drops it otherwise. Whatever the far end sends on the channels is ignored.

**Playout reports** (from 0.13.0). When an offer the TV answers opens a data channel labelled `playout`, the TV
answers each `{"ping": n}` on it with `{"type": "pong", "pong": n, "tvMs": <TV Unix ms>}` and, while the channel is
open, sends `{"type": "playout", "tvMs", ...}` every 250 ms with every number of the inbound video's stats among
`estimatedPlayoutTimestamp` (the NTP time, in the TV's clock, of the frame on screen; libwebrtc gives it only when it
can map the sender's clock to its own, which needs a round-trip time, so a TV that only receives does not send it), `jitterBufferDelay`, `jitterBufferTargetDelay`, `jitterBufferEmittedCount`,
`totalDecodeTime`, `totalProcessingDelay`, `framesReceived`, `framesDecoded` and `framesDropped`. A caller that plays
the sound on another device uses them to play it when the TV draws the picture. Other channels the caller opens are
ignored.

`stop-viewing` has the same envelope and `payload: {"viewId": "…"}`; it expects no reply, and an unknown `viewId` is
ignored. A new `view-session-with-offer` or `view-session-for-answer` replaces the current view.

**App to plugin**, `POST /messages` (the usual envelope, with the command id as `context.correlationToken` where
shown):

| Message | When | Payload |
| --- | --- | --- |
| `rtc-viewer` `viewing-answer-generated`, correlated | ICE gathering completed (the answer carries every candidate; no trickle) | `{"viewId", "answer": {"format": "SDP", "value": {"sdp": "…"}}}` |
| `android-tv` `view-session-failed`, correlated | The offer could not be answered | `{"viewId", "code": "OFFER_REJECTED" \| "ANSWER_TIMEOUT" \| "OFFER_TIMEOUT" \| "ANSWER_REJECTED", "message"}` (message at most 256 characters) |
| `rtc-viewer` `viewing-offer-generated`, correlated | ICE gathering completed on a view the TV offers | `{"viewId", "offer": {"format": "SDP", "value": "…"}}` |
| `rtc-viewer` `viewing-answer-accepted`, correlated with the answer command | The caller's answer was applied | `{"viewId"}` |
| `rtc-viewer` `viewing-ended`, not correlated | A view that had answered ended | `{"viewId", "reason"}` |

`OFFER_REJECTED` covers a payload that fails validation, an offer WebRTC cannot parse or that has no stream to
receive, a TV that may not open a screen from the background (`make setup-tv`), and a view replaced before it
answered. `ANSWER_TIMEOUT` is ICE gathering still running 5 seconds after the command. `OFFER_TIMEOUT` is the same for a view the TV offers (ICE gathering still running after 5 seconds).
`ANSWER_REJECTED` answers a `complete-viewing-with-answer` that cannot be applied (see above). `INVALID_LEASE` is part of the
contract but never sent: the answer goes out before the hold opens, so a lease the server refuses ends the view with
`SESSION_ENDED`.

`reason` is one of `STOPPED_BY_USER` (Back or Home on the remote, or anything that stops the viewer screen),
`STOPPED_BY_REQUEST` (`stop-viewing`), `SESSION_ENDED` (the hold returned), `CONNECTION_LOST` (ICE or the peer failed,
or no media for 15 seconds after connecting), `MAX_DURATION`, `REPLACED` and `NO_ANSWER` (an offered view whose answer did not arrive within 35 seconds).

**Directions.** The offer decides what flows. The TV receives every stream the offer sends. Its microphone goes back
only when the offer's first audio section asks to receive (`sendrecv` or `recvonly`, or no direction line) and the TV
has a microphone with `RECORD_AUDIO` granted (`make setup-tv` grants it where there is one). The capture is
voice-communication audio with the platform's echo canceller and noise suppressor plus WebRTC's own echo
cancellation, so the far end's voice playing on the TV's speakers is not sent back. A TV without a microphone answers
audio `recvonly`.

**The hold.** A view whose offer came with a `sessionLease` holds it: after the answer is posted the app opens
`GET {apiBase}/message-requests/{messageRequest}/hold` with its access token and no timeout, and keeps it open while
the view lasts. Any response, of any status, or any failure ends
the view with `SESSION_ENDED`; ending the view any other way cancels the call.

**State.** Every report carries `reports.viewer`: `{"state": "IDLE" | "CONNECTING" | "PLAYING"}` plus `viewId` unless
`IDLE`, and from 0.11.0 `microphone` (whether the TV can send its microphone; the plugin then declares a `SENDRECV`
audio stream) and from 0.12.0 `viewerOffer: true` (the app can make the offer). `CONNECTING` runs from the command until media arrives. A report is sent whenever the state changes. The
plugin decodes report claims strictly, so the plugin release that knows `viewer` must deploy before this app release.

## Layout

```
devices/android-tv/
├── Makefile                 the whole public surface (build, lint, test, install, deploy)
├── build.gradle.kts         shared strict gates for every module
├── config/detekt/detekt.yml detekt exceptions, each with a reason
├── gradle/libs.versions.toml every dependency version, in one place
├── protocol/                pure Kotlin (JVM), no Android imports, fast tests
│   └── src/main/kotlin/com/portoperatingsystem/tv/protocol/
│       ├── command/         FCM data → typed Command (decoding, validation, display time by priority)
│       └── media/           portos-media URI parsing and deep-link resolution
└── app/                     the Android app
    └── src/main/kotlin/com/portoperatingsystem/tv/
        ├── auth/            device-code pairing, Keystore key, DPoP proofs, token storage
        ├── cloud/           Port OS HTTP client (establish, reports)
        ├── messaging/       FirebaseMessagingService, token rotation
        ├── control/         command execution: launcher, media keys, volume, notification and audio dispatch,
        │                    the accessibility service (remote keys, screenshots) and its upload
        ├── playback/        play-uri, play-video, play-audio, slideshows: Media3 ExoPlayer + MediaSession foreground service,
        │                    file downloads
        ├── surface/         generative UI: A2UI parser (a2ui/), gateway WebSocket (gateway/), Compose renderer (render/),
        │                    surface controller and activity, vendored PortosTokens.kt
        ├── state/           media-session listener, state snapshot and reports, workers
        └── ui/              pairing and status screens, text notification overlay, the full-screen player (leanback)
```

Rule of thumb: anything that can be decided without Android lives in `:protocol` and is unit tested on the
JVM. `:app` is the thin layer that touches Android APIs and is tested with Robolectric and on devices.

## Tests

- `make test`: JVM unit tests for `:protocol` (media URIs, deep links, command decoding) and for `:app`
  (DPoP proofs, the HTTP client and the pairing flow against `MockWebServer` under Robolectric, command
  execution against a fake `DevicePort`, report claims).
- Screenshot tests (Roborazzi, under Robolectric native graphics) render each component and a full surface against
  goldens in `app/src/test/screenshots/`. `make test` verifies them; `make record-screenshots` re-records after an
  intended change.
- The `reports.generativeUi` registration the app sends is pinned by `app/src/test/resources/generative-ui-registration.json`
  (`CapabilityTest` fails on any difference). After an intended change to a component's schema, `make record-registration`
  rewrites the golden; review the diff, since the backend plugin validates every surface against it.
- `app/src/test/resources/customer-surfaces.json` holds the customer surfaces (a list, timers, product cards, two
  columns, a bound status line) as an agent sends them. `CustomerSurfacesScreenshotTest` runs each through the
  controller, reads it back with `get-surface` and screenshots it; the backend plugin validates the same file (its
  `testdata/customer-surfaces.json` is a verbatim copy), so change both together.
- `make test-device`: instrumented tests on the connected emulator or TV (`ADB_SERIAL`). None exist yet;
  on-device behavior was verified by hand (see the design doc's spike findings).
- End-to-end against a real backend: the backend's functional tests cover the plugin with a fake FCM; the
  app's side is covered by `make test-device` with a local server (see the design doc's test plan).

Emulators cannot run YouTube ("not supported on this device"), so launch tests assert the intent the app
starts; the real TV verifies playback.

## Lint

`make lint` fails on any finding. Nothing is baselined.

- **Kotlin compiler:** all warnings are errors, progressive mode on; `:protocol` uses explicit API mode.
- **ktlint** (`android_studio` style, 120 columns): formatting. `make format` fixes what it can.
- **detekt** with `allRules = true` and `maxIssues: 0`: every rule, including opt-in ones. Exceptions live in
  `config/detekt/detekt.yml` with a reason each.
- **Android Lint:** `warningsAsErrors`, `checkAllWarnings`, `abortOnError`.

## Configuration

Per-environment values are build properties, not secrets, and are committed in `app/environments/<env>.properties`:
the Port OS API base URL, the OAuth client id, and the Firebase app options (project id, application id,
API key, sender id). `make ENV=pilot` selects one; the default is `pilot`.

## Deploy

`make deploy ENV=pilot` builds a signed release APK, uploads it to the public downloads bucket and creates the
GitHub release `v<versionName>` in portpowered/portos-android-tv with it (tagging the
commit on `main`), then prints both download URLs. The setup guide links to the GitHub one. The signing key is read from Secret Manager
(`portos-android-tv-signing-keystore`, `-password`); it never lives in the repository. Releases are manual.

In GitHub Actions, `ci.yml` runs lint, tests and a build on every push and pull request, and pushing a tag that matches `versionName` (`v0.6.1`) runs `release.yml`.
It builds the signed APK and attaches `portos-android-tv.apk` and `portos-android-tv-<version>.apk` to a GitHub
release, so the `releases/latest/download/portos-android-tv.apk` link always serves the newest one. The release
workflow needs the repository secrets `PORTOS_TV_KEYSTORE_BASE64` and `PORTOS_TV_KEYSTORE_PASSWORD`, holding the same
key as Secret Manager: an APK signed with another key cannot update an installed app.

## Gotchas

- `play-uri`, `play-video`, `play-audio` and text notifications need the same `make setup-tv` permission as a launch; without it the app
  logs `BACKGROUND_LAUNCH_NOT_ALLOWED`. Media3 session ids are unique per process, so tests that start
  `PlaybackService` destroy it afterwards.
- The accessibility service cannot be enabled from the app and Google TV has no settings screen for it, so
  `make setup-tv` writes `enabled_accessibility_services` over `adb`. Any setup step that rewrites that setting
  must append, or it turns off the TV's other accessibility services.
- Local adb uses the `dadb` client (Apache 2.0, pure Kotlin, ~130 KB). `LocalAdb` caches whether the daemon is usable
  and only probes on a schedule (open: 10 min, port closed: 15 min, key not allowed: 6 h, error: 5 min), because each
  probe of an unallowed key shows the TV's prompt again. Commands never probe; they use the cached answer and fall back
  to the accessibility service. Keep `InputRouter` the only place that chooses between the two.
- `GLOBAL_ACTION_DPAD_*` are API 33 constants that lint rejects at `minSdk` 26, so `KeyDispatcher` spells out the
  values; keep them in step with `AccessibilityService`.
- Without `make setup-tv`, launches fail silently: Android logs `BAL_BLOCK` and the app's `startActivity` returns
  normally. The app reports the missing permission as a state attribute so the agent can tell you.
- A plain `https://youtube.com/watch` intent resolves to a browser stub on Google TV; the app always targets
  `com.google.android.youtube.tv` explicitly.
- Deep standby can delay or drop FCM delivery, and the app cannot turn the TV on.
- Gradle needs JDK 17–21; the Makefile picks `~/scoop/apps/temurin21-jdk` when present. Newer JDKs fail early.
- On Windows, `make` runs recipes with `cmd.exe`, so the Makefile calls `gradlew.bat`. Do not pipe the first
  build of a session (`make build | tail`): the Gradle daemon it starts inherits the pipe and the pipe never closes.
- `MediaUri` uses `URLDecoder.decode(String, String)`: the `Charset` overload only exists from Android 13.
  `:protocol` is Android-linted for exactly this reason.
