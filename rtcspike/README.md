# rtcspike: WebRTC viewer spike

A throwaway app that checks whether the TV can play a live WebRTC session: it takes a full SDP offer, answers it
without trickle and plays the remote video full screen. It is not shipped and is not part of `make release`. Design:
`docs/design/2026-12-05-rtc-viewer.md` in portos-backend.

It has its own application id, `com.portoperatingsystem.tv.rtcspike`, so installing it never replaces the paired
Port OS TV app.

## Run it

```sh
./gradlew :rtcspike:assembleDebug
adb install -r rtcspike/build/outputs/apk/debug/rtcspike-debug.apk
adb shell am start -n com.portoperatingsystem.tv.rtcspike/.ViewerActivity --es offer "$(base64 -w0 offer.sdp)"
adb logcat -s RtcViewerSpike:*
```

The answer comes back in logcat as `ANSWER_BEGIN`, base64 `ANSWER_PART` lines and `ANSWER_END`. After that the app
logs `inbound-rtp` stats (decoder, frames, loss, jitter buffer) every 2 s. The driver that made the offers lived in
the spike's scratch space and is not committed.

## Results (2026-12-05, TCL TV, armeabi-v7a)

Ring's live view (H264 High 1080p, Opus) played through the hardware decoder `c2.mtk.avc.decoder`, about 3 to 4.5 s
from offer to connected. The library adds 6.6 MB of native code per ARM ABI.
