package app.videoprivate.video_private

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import app.videoprivate.video_private.vault.DebugCrashDiagnostics
import app.videoprivate.video_private.vault.VaultSessionManager
import app.videoprivate.video_private.vault.VprivAwareDataSourceFactory
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory

@UnstableApi
class MediaSurfaceFactory(
    private val messenger: BinaryMessenger,
    private val vaultManager: VaultSessionManager,
    private val diagnostics: DebugCrashDiagnostics
) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView =
        MediaSurface(context, messenger, viewId, vaultManager, diagnostics)
}

// PlayerView's default video output is a SurfaceView. Flutter draws the controls.
@UnstableApi
private class MediaSurface(
    context: Context,
    messenger: BinaryMessenger,
    id: Int,
    vaultManager: VaultSessionManager,
    private val diagnostics: DebugCrashDiagnostics
) : PlatformView, Player.Listener {
    private val channel = MethodChannel(messenger, "vp/player/$id")
    private val handler = Handler(Looper.getMainLooper())
    private val exo: ExoPlayer
    private val surface: PlayerView
    private var closed = false
    private var videoDecoderName: String = ""
    private var currentVideoFormat: Format? = null
    private var currentAudioFormat: Format? = null
    private val ticker = Runnable { update() }

    init {
        diagnostics.breadcrumb("MEDIA3_INIT_START id=$id")
        exo = ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(VprivAwareDataSourceFactory(context, vaultManager))
            )
            .build().apply {
                setAudioAttributes(AudioAttributes.DEFAULT, true)
                setHandleAudioBecomingNoisy(true)
                addListener(this@MediaSurface)
                addAnalyticsListener(object : AnalyticsListener {
                    override fun onVideoDecoderInitialized(
                        eventTime: AnalyticsListener.EventTime,
                        decoderName: String,
                        initializedTimestampMs: Long,
                        initializationDurationMs: Long
                    ) {
                        videoDecoderName = decoderName
                        publishMediaInfo()
                    }

                    override fun onVideoInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: Format,
                        decoderReuseEvaluation: DecoderReuseEvaluation?
                    ) {
                        currentVideoFormat = format
                        publishMediaInfo()
                    }

                    override fun onAudioInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: Format,
                        decoderReuseEvaluation: DecoderReuseEvaluation?
                    ) {
                        currentAudioFormat = format
                        publishMediaInfo()
                    }
                })
            }
        diagnostics.breadcrumb("MEDIA3_EXO_BUILT id=$id")
        surface = PlayerView(context).apply {
            useController = false
            setShutterBackgroundColor(0xFF0C0E12.toInt())
            (videoSurfaceView as? SurfaceView)?.setSecure(true)
            player = exo
        }
        diagnostics.breadcrumb("MEDIA3_PLAYERVIEW_READY id=$id")
        channel.setMethodCallHandler { call, reply ->
            if (closed) {
                reply.success(null)
                return@setMethodCallHandler
            }
            try {
                when (call.method) {
                    "open" -> {
                        val uri = Uri.parse(call.argument<String>("uri"))
                        diagnostics.breadcrumb("MEDIA3_OPEN scheme=${uri.scheme}")
                        if (uri.scheme != "content" && uri.scheme != "vpriv" &&
                            uri.scheme != "file" && uri.scheme != "nas"
                        ) {
                            reply.error("source", null, null)
                            return@setMethodCallHandler
                        }
                        val builder = MediaItem.Builder().setUri(uri)
                        val rawSubs = call.argument<List<Map<String, Any?>>>("subtitles")
                        if (!rawSubs.isNullOrEmpty()) {
                            val subConfigs = rawSubs.mapNotNull { row ->
                                val subUriStr = row["uri"] as? String ?: return@mapNotNull null
                                val subUri = Uri.parse(subUriStr)
                                if (subUri.scheme != "vpriv-sub" && subUri.scheme != "nas-sub") {
                                    return@mapNotNull null
                                }
                                val format = (row["format"] as? String)?.lowercase()
                                val mime = when (format) {
                                    "srt" -> MimeTypes.APPLICATION_SUBRIP
                                    "vtt" -> MimeTypes.TEXT_VTT
                                    "ass", "ssa" -> MimeTypes.TEXT_SSA
                                    else -> MimeTypes.APPLICATION_SUBRIP
                                }
                                MediaItem.SubtitleConfiguration.Builder(subUri)
                                    .setMimeType(mime)
                                    .setLabel(row["name"] as? String)
                                    .setLanguage(row["language"] as? String)
                                    .build()
                            }
                            builder.setSubtitleConfigurations(subConfigs)
                        }
                        exo.setMediaItem(builder.build(), call.argument<Number>("ms")!!.toLong())
                        exo.setPlaybackSpeed(call.argument<Number>("speed")!!.toFloat())
                        exo.playWhenReady = call.argument<Boolean>("play") == true
                        exo.prepare()
                        diagnostics.breadcrumb("MEDIA3_PREPARE_OK")
                    }
                    "play" -> {
                        if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                        exo.play()
                    }
                    "pause" -> exo.pause()
                    "seek" -> exo.seekTo((call.arguments as Number).toLong())
                    "speed" -> exo.setPlaybackSpeed((call.arguments as Number).toFloat())
                    "resize" -> {
                        surface.resizeMode = when (call.arguments as? String) {
                            "fill" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            "stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                    }
                    "subtitleScale" -> {
                        val scale = ((call.arguments as? Number)?.toFloat() ?: 1.0f).coerceIn(0.6f, 2.2f)
                        surface.subtitleView?.setFractionalTextSize(
                            SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * scale
                        )
                    }
                    "track" -> selectTrack(call.arguments as String)
                    "close" -> dispose()
                    else -> {
                        reply.notImplemented()
                        return@setMethodCallHandler
                    }
                }
                reply.success(null)
            } catch (e: IllegalStateException) {
                diagnostics.recordThrowable("media3_open_ise", e)
                exo.pause()
                channel.invokeMethod("failure", "unsupported")
                reply.success(null)
            } catch (t: Throwable) {
                diagnostics.recordThrowable("media3_cmd_err", t)
                exo.pause()
                channel.invokeMethod("failure", "failed")
                reply.success(null)
            }
        }
    }

    private fun publishMediaInfo() {
        if (closed) return
        val vf = currentVideoFormat ?: exo.videoFormat
        val af = currentAudioFormat ?: exo.audioFormat
        val colorInfo = vf?.colorInfo
        val hdr = when (colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ / BT.2020)"
            C.COLOR_TRANSFER_HLG -> "HLG (BT.2020)"
            else -> if (colorInfo?.colorSpace == C.COLOR_SPACE_BT2020) "BT.2020" else "SDR"
        }
        channel.invokeMethod("info", mapOf(
            "decoder" to videoDecoderName,
            "width" to (vf?.width?.takeIf { it > 0 } ?: 0),
            "height" to (vf?.height?.takeIf { it > 0 } ?: 0),
            "fps" to (vf?.frameRate?.takeIf { it > 0f }?.toDouble() ?: 0.0),
            "videoCodec" to shortCodecName(vf?.sampleMimeType),
            "audioCodec" to shortCodecName(af?.sampleMimeType),
            "hdr" to hdr
        ))
    }

    private fun shortCodecName(mime: String?): String = when (mime?.lowercase()) {
        MimeTypes.VIDEO_H265 -> "HEVC"
        MimeTypes.VIDEO_H264 -> "H.264"
        MimeTypes.VIDEO_AV1 -> "AV1"
        MimeTypes.VIDEO_VP9 -> "VP9"
        MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
        MimeTypes.AUDIO_AAC -> "AAC"
        MimeTypes.AUDIO_AC3 -> "AC-3"
        MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3"
        MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD -> "DTS"
        MimeTypes.AUDIO_TRUEHD -> "TrueHD"
        MimeTypes.AUDIO_OPUS -> "Opus"
        MimeTypes.AUDIO_FLAC -> "FLAC"
        MimeTypes.AUDIO_MPEG -> "MP3"
        null, "" -> ""
        else -> mime.substringAfter('/').uppercase()
    }

    private fun update() {
        if (closed) return
        handler.removeCallbacks(ticker)
        val ended = exo.playbackState == Player.STATE_ENDED
        surface.keepScreenOn = exo.playWhenReady && !ended
        channel.invokeMethod("state", mapOf(
            "position" to exo.currentPosition.coerceAtLeast(0),
            "duration" to exo.duration.coerceAtLeast(0),
            "playing" to (exo.playWhenReady && !ended),
            "loading" to (exo.playbackState == Player.STATE_BUFFERING),
            "seekable" to exo.isCurrentMediaItemSeekable,
            "completed" to ended
        ))
        if (exo.isPlaying) handler.postDelayed(ticker, 350)
    }

    override fun onEvents(player: Player, events: Player.Events) = update()

    override fun onPlayerError(error: PlaybackException) {
        val unsupported = when (error.errorCode) {
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> true
            else -> false
        }
        channel.invokeMethod("failure", if (unsupported) "unsupported" else "failed")
    }

    override fun onTracksChanged(tracks: Tracks) {
        // Media3 can continue with audio only when none of the video formats
        // is supported, or silently play video when none of the audio formats
        // (e.g. DTS / TrueHD / AC-3) is supported. Do not classify disabled or
        // encrypted tracks as unsupported.
        fun allUnsupported(groups: List<Tracks.Group>): Boolean =
            groups.isNotEmpty() && groups.all { group ->
                (0 until group.length).all { i ->
                    group.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_SUBTYPE ||
                        group.getTrackSupport(i) == C.FORMAT_UNSUPPORTED_TYPE
                }
            }

        val videos = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val audios = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (allUnsupported(videos) || allUnsupported(audios)) {
            exo.pause()
            channel.invokeMethod("failure", "unsupported")
            return
        }
        val rows = mutableListOf<Map<String, Any>>()
        tracks.groups.forEachIndexed { index, group ->
            val kind = when (group.type) {
                C.TRACK_TYPE_AUDIO -> "audio"
                C.TRACK_TYPE_TEXT -> "text"
                else -> return@forEachIndexed
            }
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                rows.add(mapOf(
                    "id" to "$index:$i",
                    "kind" to kind,
                    "label" to (format.label ?: format.language ?: format.sampleMimeType ?: "#${index + 1}"),
                    "selected" to group.isTrackSelected(i)
                ))
            }
        }
        channel.invokeMethod("tracks", rows)
    }

    private fun selectTrack(id: String) {
        val builder = exo.trackSelectionParameters.buildUpon()
        if (id == "off") {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            val parts = id.split(":").map { it.toInt() }
            val group = exo.currentTracks.groups.getOrNull(parts[0]) ?: return
            if (parts[1] !in 0 until group.length) return
            builder.setTrackTypeDisabled(group.type, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, parts[1]))
        }
        exo.trackSelectionParameters = builder.build()
    }

    override fun getView(): View = surface

    override fun dispose() {
        if (closed) return
        closed = true
        handler.removeCallbacks(ticker)
        channel.setMethodCallHandler(null)
        surface.keepScreenOn = false
        (surface.videoSurfaceView as? SurfaceView)?.visibility = View.GONE
        surface.player = null
        exo.removeListener(this)
        exo.release()
    }
}
