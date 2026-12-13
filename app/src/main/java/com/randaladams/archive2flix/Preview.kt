package com.randaladams.archive2flix

import android.view.View
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

/**
 * Streams the archive.org file with Media3 ExoPlayer — the same engine as the Firestick app —
 * so you can check it's the right movie and that it plays before downloading.
 */
@OptIn(UnstableApi::class)
@Composable
fun PreviewScreen(title: String, url: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var info by remember { mutableStateOf("Connecting to archive.org…") }
    var error by remember { mutableStateOf<String?>(null) }
    // The title bar follows the player's own controls: shown at first and on tap, hidden a few seconds into playback.
    var overlayVisible by remember { mutableStateOf(true) }

    val player = remember {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent("archive2flix/1.0 (personal media library)")
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(30_000)
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(ctx).setDataSourceFactory(http))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(url))
                prepare()
                playWhenReady = true
            }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_BUFFERING && info.startsWith("Connecting")) info = "Buffering…"
            }

            override fun onTracksChanged(tracks: Tracks) {
                info = describeTracks(tracks)
            }

            override fun onPlayerError(e: PlaybackException) {
                error = "Can't play this file: ${e.errorCodeName}" +
                    (e.cause?.message?.let { "\n$it" } ?: "") +
                    "\nYour Firestick app will probably have trouble with it too. Try another file version."
            }
        }
        player.addListener(listener)
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            player.removeListener(listener)
            player.release()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { c ->
                PlayerView(c).apply {
                    this.player = player
                    keepScreenOn = true
                    setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                    controllerShowTimeoutMs = 3000
                    controllerHideOnTouch = true
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { visibility ->
                            overlayVisible = visibility == View.VISIBLE
                        }
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
        )

        // An error stays on screen; otherwise the bar fades out with the controls.
        AnimatedVisibility(
            visible = overlayVisible || error != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            Column(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.55f))) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, contentDescription = "Close preview", tint = Color.White) }
                    Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
                Text(info, color = Color.White, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                error?.let {
                    Text(it, color = Color(0xFFFF8A80), style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
                }
            }
        }
    }
}

/** e.g. "Video: H.264 1280×720 · Audio: AAC" — handy for knowing the Firestick will cope. */
@OptIn(UnstableApi::class)
private fun describeTracks(tracks: Tracks): String {
    val parts = mutableListOf<String>()
    for (group in tracks.groups) {
        if (!group.isSelected) continue
        val f = group.getTrackFormat(0)
        val codec = prettyCodec(f.sampleMimeType ?: f.codecs ?: "?")
        when (group.type) {
            C.TRACK_TYPE_VIDEO -> parts += "Video: $codec" + if (f.width > 0) " ${f.width}×${f.height}" else ""
            C.TRACK_TYPE_AUDIO -> parts += "Audio: $codec"
        }
    }
    return if (parts.isEmpty()) "Loading…" else parts.joinToString(" · ")
}

private fun prettyCodec(mime: String): String = when (mime) {
    "video/avc" -> "H.264"
    "video/hevc" -> "H.265"
    "video/mp4v-es" -> "MPEG-4 Part 2"
    "video/x-vnd.on2.vp9" -> "VP9"
    "video/av01" -> "AV1"
    "audio/mp4a-latm" -> "AAC"
    "audio/mpeg" -> "MP3"
    "audio/ac3" -> "AC-3"
    "audio/eac3" -> "E-AC-3"
    "audio/opus" -> "Opus"
    else -> mime
}
