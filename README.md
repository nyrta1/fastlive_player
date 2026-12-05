# fastlive_player

Low-latency live video player for Android built on AndroidX Media3 ExoPlayer.
It was written for go2rtc camera streams (fMP4 `api/stream.mp4` and HLS
`api/stream.m3u8`) on low-end Android devices.

## Why not `video_player`

`video_player` creates ExoPlayer internally and does not expose:

* the start buffer: it waits about 2.5 s before showing video, while a
  browser (MSE) shows the first fragment;
* decoder fallback (`setEnableDecoderFallback`). Without it, when the
  hardware decoder fails (for example `OMX.rk.video_decoder.avc` on
  Rockchip), playback just fails.

## What this plugin does

| | |
|---|---|
| Start buffer | 0.5 s (`startBufferMs`, 250–2500) |
| Max buffer | ~5 s (low memory use) |
| Decoder fallback | enabled: if the hardware decoder fails, the next one is used (for example `c2.android.avc.decoder`) |
| Output | `SurfaceView` through hybrid composition |
| Audio | audio tracks are disabled, no audio focus (does not interrupt calls) |
| Live edge | for progressive fMP4, playback speeds up to 1.15× when more than 1.5 s is buffered |

Android only. On other platforms `FastLivePlayerView` renders an empty box.

## Usage

```dart
import 'package:fastlive_player/fastlive_player.dart';

final c = FastLivePlayerController();
await c.create();
c.events.listen((e) {
  // e.type: firstFrame | videoSize | state | error | tick
  debugPrint('$e');
});
await c.open(
  'https://stream.example/api/stream.mp4?src=cam_sd&st=TOKEN',
  hls: false,
  startBufferMs: 500,
);

// In the widget tree (size it with c.aspectRatio):
AspectRatio(
  aspectRatio: c.aspectRatio > 0 ? c.aspectRatio : 16 / 9,
  child: FastLivePlayerView(controller: c),
);

await c.stop();     // releases the decoder; open() can be called again
await c.dispose();  // frees the player completely
```

### Events

| type | fields |
|---|---|
| `firstFrame` | `ms` (from `open()` to the first frame on screen), `width`, `height` |
| `videoSize` | `width`, `height`, `pixelRatio` |
| `state` | `state`: `idle` / `buffering` / `ready` / `ended` |
| `error` | `code` (ExoPlayer `errorCodeName`, for example `ERROR_CODE_DECODER_INIT_FAILED`), `message`, `http` (HTTP status for network errors) |
| `tick` | once per second: `positionMs`, `bufferedMs`, `playing` |

## Publishing

### Option 1: pub.dev (public)

```bash
cd fastlive_player
flutter pub publish --dry-run   # check
flutter pub publish             # sign in with a Google account
```

In FlutterFlow, add the dependency `fastlive_player: ^1.0.0`.

### Option 2: private git repository

Push the folder to GitHub (it can be private) and, if your FlutterFlow plan
supports git dependencies, add:

```yaml
fastlive_player:
  git:
    url: https://github.com/<org>/fastlive_player.git
    ref: v1.0.0
```

## Local check before publishing

```bash
cd fastlive_player
flutter pub get
flutter analyze
```

Then add the plugin to any Flutter app by path:

```yaml
fastlive_player:
  path: ../fastlive_player
```

and run it on the device (`flutter run`) to see the first frame and the
`firstFrame ms=` log.
