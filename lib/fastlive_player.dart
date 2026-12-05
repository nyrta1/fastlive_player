/// Низкозадержочный плеер живых видеопотоков для Android
/// (AndroidX Media3 ExoPlayer):
///  * старт после ~0.5 с буфера (как MSE в браузере), а не 2.5 с;
///  * запасной декодер, если аппаратный не запустился;
///  * вывод в SurfaceView (меньше буферов декодера, чем Texture);
///  * звук не декодируется, аудиофокус не забирается;
///  * для fMP4-потока — лёгкое ускорение, чтобы держаться у «живого края».
library fastlive_player;

import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/gestures.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';

const MethodChannel _channel = MethodChannel('fastlive_player');
const String _viewType = 'fastlive_player/view';

/// Событие плеера.
class FastLiveEvent {
  FastLiveEvent._(this.type, Map<dynamic, dynamic> m)
      : ms = (m['ms'] as num?)?.toInt(),
        width = (m['width'] as num?)?.toInt(),
        height = (m['height'] as num?)?.toInt(),
        pixelRatio = (m['pixelRatio'] as num?)?.toDouble(),
        state = m['state'] as String?,
        code = m['code'] as String?,
        message = m['message'] as String?,
        http = (m['http'] as num?)?.toInt(),
        positionMs = (m['positionMs'] as num?)?.toInt(),
        bufferedMs = (m['bufferedMs'] as num?)?.toInt(),
        playing = m['playing'] as bool?;

  /// firstFrame | videoSize | state | error | tick
  final String type;

  /// firstFrame: мс от open() до первого кадра на экране.
  final int? ms;
  final int? width;
  final int? height;
  final double? pixelRatio;

  /// state: idle | buffering | ready | ended
  final String? state;

  /// error: код ExoPlayer (например ERROR_CODE_DECODER_INIT_FAILED),
  /// текст и HTTP-код ответа сервера, если ошибка сетевая.
  final String? code;
  final String? message;
  final int? http;

  /// tick (раз в секунду): позиция, запас буфера, идёт ли воспроизведение.
  final int? positionMs;
  final int? bufferedMs;
  final bool? playing;

  @override
  String toString() => 'FastLiveEvent($type ms=$ms ${width}x$height '
      'state=$state code=$code http=$http pos=$positionMs buf=$bufferedMs)';
}

/// Управление одним плеером.
///
/// ```dart
/// final c = FastLivePlayerController();
/// await c.create();
/// c.events.listen(...);
/// await c.open('https://.../api/stream.mp4?src=cam_sd&st=...');
/// // FastLivePlayerView(controller: c)
/// await c.dispose();
/// ```
class FastLivePlayerController extends ChangeNotifier {
  int? _id;
  StreamSubscription<dynamic>? _sub;
  final StreamController<FastLiveEvent> _events =
      StreamController<FastLiveEvent>.broadcast();
  bool _disposed = false;

  int _videoWidth = 0;
  int _videoHeight = 0;
  double _pixelRatio = 1.0;

  /// id нативного плеера (null — ещё не создан).
  int? get id => _id;

  Stream<FastLiveEvent> get events => _events.stream;

  /// Соотношение сторон видео (0 — пока неизвестно).
  double get aspectRatio => _videoWidth > 0 && _videoHeight > 0
      ? _videoWidth * _pixelRatio / _videoHeight
      : 0;

  Future<void> create() async {
    if (_id != null || _disposed) return;
    final id = await _channel.invokeMethod<int>('create');
    if (id == null) throw StateError('fastlive_player: create failed');
    if (_disposed) {
      unawaited(_channel.invokeMethod('dispose', {'id': id}));
      return;
    }
    _id = id;
    _sub = EventChannel('fastlive_player/events/$id')
        .receiveBroadcastStream()
        .listen(_onEvent, onError: (Object e) {
      if (!_events.isClosed) {
        _events.add(FastLiveEvent._('error', {'code': 'CHANNEL', 'message': '$e'}));
      }
    });
    notifyListeners();
  }

  /// Открыть поток. [hls] — true для .m3u8, иначе прогрессивный (fMP4/MP4).
  Future<void> open(String url, {bool hls = false, int startBufferMs = 500}) async {
    final id = _id;
    if (id == null || _disposed) return;
    _videoWidth = 0;
    _videoHeight = 0;
    await _channel.invokeMethod('open', {
      'id': id,
      'url': url,
      'hls': hls,
      'startBufferMs': startBufferMs,
    });
  }

  /// Остановить и освободить декодер (плеер можно открыть снова).
  Future<void> stop() async {
    final id = _id;
    if (id == null) return;
    await _channel.invokeMethod('stop', {'id': id});
  }

  void _onEvent(dynamic raw) {
    if (raw is! Map || _events.isClosed) return;
    final e = FastLiveEvent._(raw['event'] as String? ?? '', raw);
    if ((e.type == 'videoSize' || e.type == 'firstFrame') &&
        (e.width ?? 0) > 0 &&
        (e.height ?? 0) > 0) {
      final changed = e.width != _videoWidth || e.height != _videoHeight;
      _videoWidth = e.width!;
      _videoHeight = e.height!;
      if (e.pixelRatio != null && e.pixelRatio! > 0) _pixelRatio = e.pixelRatio!;
      if (changed && !_disposed) notifyListeners();
    }
    _events.add(e);
  }

  @override
  Future<void> dispose() async {
    if (_disposed) return;
    _disposed = true;
    final id = _id;
    _id = null;
    await _sub?.cancel();
    await _events.close();
    super.dispose();
    if (id != null) {
      try {
        await _channel.invokeMethod('dispose', {'id': id});
      } catch (_) {}
    }
  }
}

/// Экран плеера (SurfaceView через hybrid composition).
/// Растягивается на всё доступное место; соотношение сторон задавайте
/// снаружи по [FastLivePlayerController.aspectRatio].
class FastLivePlayerView extends StatelessWidget {
  const FastLivePlayerView({super.key, required this.controller});

  final FastLivePlayerController controller;

  @override
  Widget build(BuildContext context) {
    final id = controller.id;
    if (id == null || defaultTargetPlatform != TargetPlatform.android) {
      return const SizedBox.expand();
    }
    return PlatformViewLink(
      key: ValueKey<int>(id),
      viewType: _viewType,
      surfaceFactory: (context, viewController) => AndroidViewSurface(
        controller: viewController as AndroidViewController,
        gestureRecognizers: const <Factory<OneSequenceGestureRecognizer>>{},
        hitTestBehavior: PlatformViewHitTestBehavior.transparent,
      ),
      onCreatePlatformView: (params) {
        return PlatformViewsService.initExpensiveAndroidView(
          id: params.id,
          viewType: _viewType,
          layoutDirection: TextDirection.ltr,
          creationParams: <String, dynamic>{'playerId': id},
          creationParamsCodec: const StandardMessageCodec(),
        )
          ..addOnPlatformViewCreatedListener(params.onPlatformViewCreated)
          ..create();
      },
    );
  }
}
