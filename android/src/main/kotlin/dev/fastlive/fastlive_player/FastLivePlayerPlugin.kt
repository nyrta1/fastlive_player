package dev.fastlive.fastlive_player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

private const val TAG = "FastLivePlayer"
private const val CHANNEL = "fastlive_player"
private const val VIEW_TYPE = "fastlive_player/view"

/**
 * Плагин: один MethodChannel на всех, у каждого плеера свой EventChannel
 * ("fastlive_player/events/<id>") и своя SurfaceView (platform view).
 */
class FastLivePlayerPlugin : FlutterPlugin, MethodChannel.MethodCallHandler {
    private lateinit var channel: MethodChannel
    private lateinit var context: Context
    private lateinit var messenger: BinaryMessenger
    internal val players = HashMap<Int, LivePlayer>()
    private var nextId = 1

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        context = binding.applicationContext
        messenger = binding.binaryMessenger
        channel = MethodChannel(messenger, CHANNEL)
        channel.setMethodCallHandler(this)
        binding.platformViewRegistry.registerViewFactory(VIEW_TYPE, LiveViewFactory(this))
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        players.values.forEach { it.dispose() }
        players.clear()
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "create" -> {
                    val id = nextId++
                    players[id] = LivePlayer(context, messenger, id)
                    result.success(id)
                }
                "open" -> {
                    val p = player(call) ?: return result.error("no_player", "unknown id", null)
                    p.open(
                        url = call.argument<String>("url") ?: "",
                        hls = call.argument<Boolean>("hls") ?: false,
                        startBufferMs = call.argument<Int>("startBufferMs") ?: 500,
                    )
                    result.success(null)
                }
                "stop" -> {
                    player(call)?.stop()
                    result.success(null)
                }
                "dispose" -> {
                    val id = call.argument<Int>("id") ?: -1
                    players.remove(id)?.dispose()
                    result.success(null)
                }
                else -> result.notImplemented()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "method ${call.method} failed", e)
            result.error("failed", e.message, null)
        }
    }

    private fun player(call: MethodCall): LivePlayer? =
        players[call.argument<Int>("id") ?: -1]
}

/** Один плеер: ExoPlayer + события во Flutter. Всё на главном потоке. */
@OptIn(UnstableApi::class)
class LivePlayer(
    private val context: Context,
    messenger: BinaryMessenger,
    private val id: Int,
) : Player.Listener {

    private val main = Handler(Looper.getMainLooper())
    private val events = EventChannel(messenger, "fastlive_player/events/$id")
    private var sink: EventChannel.EventSink? = null

    private var player: ExoPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var hls = false
    private var openedAt = 0L
    private var firstFrameSent = false
    private var speed = 1f

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val buffered = p.totalBufferedDuration
            send(
                mapOf(
                    "event" to "tick",
                    "positionMs" to p.currentPosition,
                    "bufferedMs" to buffered,
                    "playing" to p.isPlaying,
                )
            )
            // Догоняем «живой край» в прогрессивном fMP4: если набежал
            // запас, чуть ускоряемся (как делают браузерные плееры).
            if (!hls) {
                val target = when {
                    buffered > 1500 -> 1.15f
                    buffered < 600 -> 1.0f
                    else -> speed
                }
                if (target != speed) {
                    speed = target
                    p.playbackParameters = PlaybackParameters(speed)
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    init {
        events.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                sink = events
            }

            override fun onCancel(arguments: Any?) {
                sink = null
            }
        })
    }

    fun open(url: String, hls: Boolean, startBufferMs: Int) {
        stop()
        this.hls = hls
        firstFrameSent = false
        speed = 1f

        val start = startBufferMs.coerceIn(250, 2500)
        val afterRebuffer = maxOf(start, 1000)
        val minBuffer = maxOf(afterRebuffer, 1500)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ minBuffer,
                /* maxBufferMs = */ maxOf(minBuffer, 5000),
                /* bufferForPlaybackMs = */ start,
                /* bufferForPlaybackAfterRebufferMs = */ afterRebuffer,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        // Аппаратный декодер не запустился → ExoPlayer берёт следующий
        // (например c2.android.avc.decoder вместо OMX.rk.video_decoder.avc).
        val renderers = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)

        val p = ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .build()
        p.volume = 0f
        // Аудио не декодируем вовсе — меньше CPU, звук не нужен.
        p.trackSelectionParameters = p.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            .build()
        p.addListener(this)
        surfaceView?.let { p.setVideoSurfaceView(it) }

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("FastLivePlayer")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8000)
            .setReadTimeoutMs(15000)

        val item = MediaItem.Builder()
            .setUri(Uri.parse(url))
            .apply {
                if (hls) {
                    setMimeType(MimeTypes.APPLICATION_M3U8)
                    setLiveConfiguration(
                        MediaItem.LiveConfiguration.Builder()
                            .setTargetOffsetMs(1500)
                            .build()
                    )
                }
            }
            .build()

        val source: MediaSource = if (hls) {
            HlsMediaSource.Factory(http).createMediaSource(item)
        } else {
            ProgressiveMediaSource.Factory(http).createMediaSource(item)
        }

        player = p
        openedAt = SystemClock.elapsedRealtime()
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 1000)
        Log.i(TAG, "[$id] open hls=$hls start=${start}ms")
    }

    fun stop() {
        main.removeCallbacks(ticker)
        val p = player ?: return
        player = null
        try {
            p.removeListener(this)
            surfaceView?.let { p.clearVideoSurfaceView(it) }
            p.stop()
            p.release()
        } catch (e: Throwable) {
            Log.w(TAG, "[$id] release failed", e)
        }
    }

    fun dispose() {
        stop()
        events.setStreamHandler(null)
        sink = null
        surfaceView = null
    }

    fun attachSurface(view: SurfaceView) {
        surfaceView = view
        player?.setVideoSurfaceView(view)
    }

    fun detachSurface(view: SurfaceView) {
        player?.clearVideoSurfaceView(view)
        if (surfaceView === view) surfaceView = null
    }

    // ------------------------------------------------------------ Listener

    override fun onRenderedFirstFrame() {
        if (firstFrameSent) return
        firstFrameSent = true
        val size = player?.videoSize ?: VideoSize.UNKNOWN
        send(
            mapOf(
                "event" to "firstFrame",
                "ms" to (SystemClock.elapsedRealtime() - openedAt),
                "width" to size.width,
                "height" to size.height,
            )
        )
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width <= 0 || videoSize.height <= 0) return
        send(
            mapOf(
                "event" to "videoSize",
                "width" to videoSize.width,
                "height" to videoSize.height,
                "pixelRatio" to videoSize.pixelWidthHeightRatio.toDouble(),
            )
        )
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        val state = when (playbackState) {
            Player.STATE_IDLE -> "idle"
            Player.STATE_BUFFERING -> "buffering"
            Player.STATE_READY -> "ready"
            Player.STATE_ENDED -> "ended"
            else -> "unknown"
        }
        send(mapOf("event" to "state", "state" to state))
    }

    override fun onPlayerError(error: PlaybackException) {
        var http: Int? = null
        var cause: Throwable? = error.cause
        while (cause != null) {
            if (cause is HttpDataSource.InvalidResponseCodeException) {
                http = cause.responseCode
                break
            }
            cause = cause.cause
        }
        Log.e(TAG, "[$id] ${error.errorCodeName}: ${error.message}", error)
        send(
            mapOf(
                "event" to "error",
                "code" to error.errorCodeName,
                "message" to (error.message ?: "") +
                    (error.cause?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: ""),
                "http" to http,
            )
        )
    }

    private fun send(data: Map<String, Any?>) {
        val s = sink ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            s.success(data)
        } else {
            main.post { sink?.success(data) }
        }
    }
}

/** Фабрика SurfaceView для Flutter (platform view). */
class LiveViewFactory(private val plugin: FastLivePlayerPlugin) :
    PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        val playerId = ((args as? Map<*, *>)?.get("playerId") as? Number)?.toInt() ?: -1
        return LivePlatformView(context, plugin, playerId)
    }
}

class LivePlatformView(
    context: Context,
    private val plugin: FastLivePlayerPlugin,
    private val playerId: Int,
) : PlatformView {
    private val surface = SurfaceView(context)

    init {
        plugin.players[playerId]?.attachSurface(surface)
    }

    override fun getView(): View = surface

    override fun dispose() {
        plugin.players[playerId]?.detachSurface(surface)
    }
}
