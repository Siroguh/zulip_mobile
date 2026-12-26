package chat.zurill.android.workspace

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.*
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.io.File
import kotlinx.coroutines.*

private class PlaybackSession(context: Context) : SurfaceHolder.Callback {
    private val player = MediaPlayer()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { if (it < 0) pause() }.build()
    private var released = false
    private var foreground = false
    private var startWhenReady = false
    var playing by mutableStateOf(false)
        private set
    var duration by mutableIntStateOf(0)
        private set
    var position by mutableIntStateOf(0)
        private set
    var ratio by mutableFloatStateOf(0f)
        private set
    var failed by mutableStateOf(false)
        private set

    init {
        player.setAudioAttributes(attributes)
        player.setOnErrorListener { _, _, _ ->
            playing = false
            audio.abandonAudioFocusRequest(focus)
            failed = true
            true
        }
        player.setOnPreparedListener {
            if (released) return@setOnPreparedListener
            duration = it.duration
            if (duration <= 0) failed = true
            else if (startWhenReady && foreground) play()
        }
        player.setOnVideoSizeChangedListener { _, width, height ->
            if (width > 0 && height > 0) ratio = width.toFloat() / height
        }
        player.setOnCompletionListener {
            playing = false
            position = duration
            audio.abandonAudioFocusRequest(focus)
        }
    }

    suspend fun prepare(directory: File, downloads: Downloads, file: Attachment, original: MediaOriginal, progress: (Long, Long?) -> Unit) {
        startWhenReady = foreground
        withContext(Dispatchers.IO) {
            // Unlink before writing any private bytes. Only open descriptors keep it alive.
            val path = File.createTempFile("playback-", null, directory)
            val descriptor = ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
                check(path.delete())
                downloads.temporaryCopy(file, output, progress)
                withContext(Dispatchers.Main.immediate) {
                    ensureActive()
                    player.setDataSource(descriptor.fileDescriptor, 0, descriptor.statSize)
                    original.replacePlayback(descriptor.dup())
                    player.prepareAsync()
                }
            }
        }
    }

    fun resume() { foreground = true }
    fun background() { foreground = false; pause() }

    fun play() {
        if (released || !foreground || failed || duration <= 0) return
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        if (position == duration) seek(0)
        player.start()
        playing = true
    }

    fun pause() {
        startWhenReady = false
        if (!playing || released) return
        player.pause()
        playing = false
        audio.abandonAudioFocusRequest(focus)
    }

    fun seek(ms: Int) {
        if (released || failed) return
        position = ms.coerceIn(0, duration)
        player.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
    }

    fun update() { if (playing && !released) position = player.currentPosition.coerceIn(0, duration) }
    fun release() {
        released = true
        audio.abandonAudioFocusRequest(focus)
        player.release()
    }

    override fun surfaceCreated(holder: SurfaceHolder) { if (!released) player.setDisplay(holder) }
    override fun surfaceDestroyed(holder: SurfaceHolder) { if (!released) player.setDisplay(null) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
}

@Composable
internal fun ColumnScope.Playback(downloads: Downloads, file: Attachment, original: MediaOriginal, playVideo: Boolean) {
    var attempt by remember { mutableIntStateOf(if (playVideo) 1 else 0) }
    if (playVideo) SideEffect { downloads.playbackStarted(file) }
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (attempt == 0) Button({ attempt++ }, shape = control) {
            Text(stringResource(if (file.isVideo) R.string.play_video else R.string.play_audio))
        } else key(attempt) { Player(downloads, file, original) { attempt++ } }
    }
}

@Composable
private fun Player(downloads: Downloads, file: Attachment, original: MediaOriginal, retry: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val session = remember { PlaybackSession(context) }
    var error by remember { mutableStateOf<Int?>(null) }
    var progress by remember { mutableStateOf<Pair<Long, Long?>>(0L to null) }
    DisposableEffect(session) { onDispose(session::release) }
    LifecycleResumeEffect(session) {
        session.resume()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = session.pause()
        }
        context.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
        onPauseOrDispose {
            context.unregisterReceiver(receiver)
            session.background()
        }
    }
    LaunchedEffect(session) {
        try {
            session.prepare(context.cacheDir, downloads, file, original) { bytes, total -> progress = bytes to total }
        } catch (_: PreviewLimitExceeded) {
            error = R.string.media_large
        } catch (_: Exception) {
            ensureActive()
            error = R.string.media_error
        }
    }
    val problem = if (session.failed) R.string.media_error else error
    if (problem != null) {
        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (problem == R.string.media_large) stringResource(problem, playbackLimitMiB) else stringResource(problem),
                style = type.bodyLarge)
            if (problem != R.string.media_large) TextButton(retry) { Text(stringResource(R.string.retry)) }
        }
        return
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (file.isVideo) AndroidView(factory = { ctx -> SurfaceView(ctx).apply { holder.addCallback(session) } },
                modifier = Modifier.aspectRatio(session.ratio.takeIf { it > 0 } ?: (16 / 9f)))
            if (session.duration == 0) {
                val (bytes, total) = progress
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (total != null && total > 0) LinearProgressIndicator({ bytes.toFloat() / total }, Modifier.fillMaxWidth())
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(stringResource(R.string.loading_media, Formatter.formatShortFileSize(context, bytes)), style = type.bodyMedium)
                }
            } else if (!file.isVideo) Text(file.name, Modifier.padding(24.dp), style = type.titleLarge)
        }
        if (session.duration > 0) PlaybackControls(session)
    }
}

private fun timestamp(ms: Int) = "${ms / 60000}:${(ms / 1000 % 60).toString().padStart(2, '0')}"

@Composable
private fun PlaybackControls(session: PlaybackSession) {
    LaunchedEffect(session.playing) {
        while (session.playing) {
            session.update()
            delay(300)
        }
    }
    val seek = stringResource(R.string.seek)
    var drag by remember { mutableStateOf<Float?>(null) }
    val position = drag?.toInt() ?: session.position
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Slider(value = position.toFloat(), onValueChange = { drag = it }, valueRange = 0f..session.duration.toFloat(),
            modifier = Modifier.semantics { contentDescription = seek },
            onValueChangeFinished = { drag?.let { session.seek(it.toInt()) }; drag = null })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(if (session.playing) session::pause else session::play, shape = control) {
                Text(stringResource(if (session.playing) R.string.pause else R.string.play))
            }
            Spacer(Modifier.weight(1f))
            Text("${timestamp(position)} / ${timestamp(session.duration)}", style = type.bodyMedium, fontFamily = mono)
        }
    }
}
