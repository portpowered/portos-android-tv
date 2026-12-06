# Changelog

## 0.11.0

- rtc-viewer duplex audio: when an offer's audio asks to receive (`sendrecv` or `recvonly`) and the TV has a
  microphone with `RECORD_AUDIO` granted, the answer sends the microphone back, captured as voice communication with
  echo cancellation and noise suppression. The offer decides the directions; a TV without a microphone answers audio
  `recvonly`. `make setup-tv` grants `RECORD_AUDIO` on a TV that has a microphone.
- `sessionLease` is optional: an offer from a WebRTC peer that is not a Port OS session (an agent on a computer, say)
  plays without a hold.
- `reports.viewer` carries `microphone`. The Port OS plugin that knows it must deploy before this app.
- The README's stray Windows-1252 ellipses are UTF-8 again.

## 0.10.0

- rtc-viewer: the TV answers a full WebRTC SDP offer that arrives over the device gateway, plays the stream full
  screen with hardware H.264 and Opus, and holds the session's message request open while it plays. It replies with
  `viewing-answer-generated` or `view-session-failed` and reports `viewing-ended`; Back, Home, `stop-viewing`,
  `maxDuration`, a lost connection or the end of the session end a view. See the README's "RTC viewer" section.
- State reports carry `reports.viewer` (`IDLE`, `CONNECTING`, `PLAYING`, with the `viewId`). The Port OS plugin must
  be released with the matching decoder before this app.
- The app ships `armeabi-v7a` and `arm64-v8a` native code only (the WebRTC library adds about 18 MB).

## 0.9.0

- Generative UI: the TV holds a WebSocket to the device gateway and renders A2UI v1.0 surfaces (Text, Image, Icon,
  Row, Column, List, Card, Divider, Timer) with an own Compose for TV renderer. Design tokens come from the website's
  generated `PortosTokens.kt` (`make sync-tokens`).
- Out-of-order surface messages are held for 5 seconds, then the connection resumes from `lastSequence` (with
  `surfaceId` and `showId`).
- Reports, command outcomes, screenshots and `get-surface-response` go through `POST /messages` with the user's access
  token and an `Idempotency-Key`; the signed JWS installation webhook is no longer used.
- The app registers its display capability and refreshes its token after pairing; a refused refresh shows "pair again".
- Screenshot tests (Roborazzi) and a lint rule that bans raw colors and sizes in the renderer.
