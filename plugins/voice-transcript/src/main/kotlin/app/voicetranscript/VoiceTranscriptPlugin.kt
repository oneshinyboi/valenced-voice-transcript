@file:JvmName("VoiceTranscriptPlugin")

package app.voicetranscript

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.ViewGroup
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import app.valenced.plugins.plugin
import app.valenced.xposed.api.registerNativeMethod
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Voice message transcription: downloads a Discord attachment, decodes it to
 * 16 kHz mono PCM, hands it to Android's speech recognition service through
 * EXTRA_AUDIO_SOURCE and returns the text with word timings.
 *
 * Timings do not come from the recogniser (no service advertises word timing),
 * so they are aligned from the audio's own speech/silence envelope.
 */

private const val TARGET_RATE = 16000
private val AUDIO_HOSTS = setOf("cdn.discordapp.com", "media.discordapp.net")

private class Job {
    val id: String = UUID.randomUUID().toString()
    @Volatile var result: String? = null
    @Volatile var done = false
    val partial = StringBuilder()
}

private val jobs = ConcurrentHashMap<String, Job>()
private val io = Executors.newSingleThreadExecutor()
private val main = Handler(Looper.getMainLooper())
private val appContext: Context by lazy {
    Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Context
}

@Volatile private var hostActivity: Activity? = null

private fun findPill(root: View): View? {
    val description = root.contentDescription?.toString().orEmpty()
    if (description.contains("Voice Message", ignoreCase = true)) return root
    if (root is ViewGroup) {
        for (index in 0 until root.childCount) {
            findPill(root.getChildAt(index))?.let { return it }
        }
    }
    return null
}

val voiceTranscriptPlugin = plugin {
    start {
        withAppActivity { hostActivity = it }

        registerNativeMethod("${manifest.id}.diagnostics") {
            JSONObject()
                .put("sdk", android.os.Build.VERSION.SDK_INT)
                .put("available", SpeechRecognizer.isRecognitionAvailable(appContext))
                .put("service", android.provider.Settings.Secure.getString(
                    appContext.contentResolver, "voice_recognition_service"))
                .toString()
        }

        registerNativeMethod("${manifest.id}.start") { args ->
            val url = (args as List<*>).firstOrNull() as? String
                ?: return@registerNativeMethod failJson("No URL")
            val job = Job()
            jobs[job.id] = job
            io.execute { runJob(job, url) }
            job.id
        }

        registerNativeMethod("${manifest.id}.poll") { args ->
            val id = (args as List<*>).firstOrNull() as? String ?: return@registerNativeMethod ""
            jobs[id]?.result ?: ""
        }

        // Playback. The client's own voice-message player is native and hides its
        // transport, so seeking a transcript line needs a player we control: the
        // same OGG, played from an arbitrary offset.
        registerNativeMethod("${manifest.id}.player.play") { args ->
            val list = args as List<*>
            val url = list.getOrNull(0) as? String ?: return@registerNativeMethod failJson("No URL")
            val from = (list.getOrNull(1) as? Number)?.toLong() ?: 0L
            loadPlayer(url, from)
            ""
        }

        registerNativeMethod("${manifest.id}.player.pause") {
            onPlayer { runCatching { player?.pause() } }
            ""
        }

        registerNativeMethod("${manifest.id}.pill.info") {
            val activity = hostActivity
            val pill = activity?.let { findPill(it.window.decorView) }
            val location = IntArray(2)
            pill?.getLocationOnScreen(location)
            JSONObject()
                .put("id", pill?.id ?: -1)
                .put("desc", pill?.contentDescription?.toString() ?: "")
                .put("x", location[0])
                .put("y", location[1])
                .put("w", pill?.width ?: 0)
                .put("h", pill?.height ?: 0)
                .toString()
        }

        registerNativeMethod("${manifest.id}.player.seek") { args ->
            val ms = ((args as List<*>).getOrNull(0) as? Number)?.toLong() ?: 0L
            onPlayer { runCatching { player?.seekTo(ms.toInt()) } }
            ""
        }

        registerNativeMethod("${manifest.id}.player.rewind") {
            onPlayer { runCatching { player?.pause() }; runCatching { player?.seekTo(0) } }
            ""
        }

        registerNativeMethod("${manifest.id}.player.state") {
            var position = 0
            var duration = 0
            var playing = false
            onPlayer {
                player?.let { media ->
                    runCatching { position = media.currentPosition }
                    runCatching { duration = media.duration }
                    runCatching { playing = media.isPlaying }
                }
            }
            JSONObject()
                .put("ready", playerReady)
                .put("playing", playing)
                .put("position", position)
                .put("duration", duration)
                .put("error", playerError)
                .toString()
        }

    }
    stop {
        jobs.values.forEach { it.done = true }
        jobs.clear()
        releasePlayer()
    }
}

private fun transcriptCache(url: String): File =
    File(appContext.cacheDir, "transcript-" + Integer.toHexString(url.hashCode()) + ".json")

private fun runJob(job: Job, url: String) {
    var ogg: File? = null
    try {
        val cached = transcriptCache(url)
        if (cached.isFile) {
            job.result = cached.readText()
            job.done = true
            return
        }

        val parsed = URL(url)
        if (parsed.protocol != "https" || parsed.host !in AUDIO_HOSTS) error("Not a Discord attachment URL")

        ogg = File.createTempFile("voice", ".ogg", appContext.cacheDir)
        download(url, ogg)

        val samples = decode(ogg)
        if (samples.isEmpty()) error("The attachment held no audio")

        val pcm = File.createTempFile("voice", ".pcm", appContext.cacheDir)
        FileOutputStream(pcm).use { out ->
            val buffer = java.nio.ByteBuffer.allocate(samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            samples.forEach { buffer.putShort(it) }
            out.write(buffer.array())
        }

        val spans = speechSpans(samples)
        val descriptor = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)
        pcm.delete()

        listen(job, descriptor, samples.size, spans, samples, url)
    } catch (e: Exception) {
        job.result = failJson(e.message ?: e.javaClass.simpleName)
        job.done = true
    } finally {
        ogg?.delete()
    }
}

private fun download(url: String, target: File) {
    val connection = URL(url).openConnection() as HttpURLConnection
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.instanceFollowRedirects = true
    connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
}

/** Decodes any audio track to 16 kHz mono PCM16. */
private fun decode(file: File): ShortArray {
    val extractor = MediaExtractor()
    extractor.setDataSource(file.path)

    var track = -1
    var format: MediaFormat? = null
    for (i in 0 until extractor.trackCount) {
        val candidate = extractor.getTrackFormat(i)
        val mime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
        if (mime.startsWith("audio/")) {
            track = i
            format = candidate
            break
        }
    }
    val chosen = format ?: error("No audio track")
    if (track < 0) error("No audio track")

    extractor.selectTrack(track)
    var sourceRate = chosen.getIntOr(MediaFormat.KEY_SAMPLE_RATE, 48_000)
    var channels = chosen.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, 1)

    val codec = MediaCodec.createDecoderByType(chosen.getString(MediaFormat.KEY_MIME)!!)
    codec.configure(chosen, null, null, 0)
    codec.start()

    val out = ShortList(samplesPerSecond = TARGET_RATE)
    val info = MediaCodec.BufferInfo()
    var mono = FloatArray(8_192)
    var inputDone = false
    var outputDone = false
    var floatOutput = false

    while (!outputDone) {
        if (!inputDone) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = codec.getInputBuffer(index)!!
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }

        when (val index = codec.dequeueOutputBuffer(info, 10_000)) {
            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                val changed = codec.outputFormat
                sourceRate = changed.getIntOr(MediaFormat.KEY_SAMPLE_RATE, sourceRate)
                channels = changed.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, channels)
                floatOutput = changed.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                    changed.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
            }
            MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
            else -> if (index >= 0) {
                val buffer = codec.getOutputBuffer(index)!!
                val bytesPerSample = if (floatOutput) 4 else 2
                val frames = info.size / (channels * bytesPerSample)
                if (frames > 0) {
                    if (mono.size < frames * channels) mono = FloatArray(frames * channels)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.order(java.nio.ByteOrder.nativeOrder())
                    if (floatOutput) {
                        buffer.asFloatBuffer().get(mono, 0, frames * channels)
                    } else {
                        val shorts = buffer.asShortBuffer()
                        for (i in 0 until frames * channels) mono[i] = shorts.get(i) / 32768f
                    }
                    downmix(mono, frames, channels)
                    out.append(resample(mono, frames, sourceRate))
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
    }

    codec.stop()
    codec.release()
    extractor.release()
    return out.toArray()
}

private fun MediaFormat.getIntOr(key: String, fallback: Int): Int =
    if (containsKey(key)) getInteger(key) else fallback

private fun downmix(samples: FloatArray, frames: Int, channels: Int) {
    if (channels == 1) return
    for (frame in 0 until frames) {
        var sum = 0f
        for (channel in 0 until channels) sum += samples[frame * channels + channel]
        samples[frame] = sum / channels
    }
}

private fun resample(samples: FloatArray, frames: Int, sourceRate: Int): ShortArray {
    if (frames <= 0) return ShortArray(0)
    val step = sourceRate.toDouble() / TARGET_RATE
    val count = (frames / step).toInt().coerceAtLeast(0)
    val result = ShortArray(count)
    if (step >= 1.9) {
        val window = Math.round(step).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val start = (i * step).toInt()
            var sum = 0f
            var n = 0
            for (k in 0 until window) {
                val index = start + k
                if (index < frames) { sum += samples[index]; n++ }
            }
            result[i] = clamp(if (n == 0) 0f else sum / n)
        }
    } else {
        for (i in 0 until count) {
            val position = i * step
            val index = position.toInt()
            val fraction = (position - index).toFloat()
            val a = samples[index]
            val b = samples[minOf(index + 1, frames - 1)]
            result[i] = clamp(a + (b - a) * fraction)
        }
    }
    return result
}

private fun clamp(value: Float): Short = (value.coerceIn(-1f, 1f) * 32767).toInt().toShort()

private class ShortList(private val samplesPerSecond: Int) {
    private var data = ShortArray(samplesPerSecond * 8)
    private var size = 0

    fun append(values: ShortArray) {
        if (size + values.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + values.size))
        values.copyInto(data, size)
        size += values.size
    }

    fun toArray(): ShortArray = data.copyOf(size)
}

/** Speech spans, in seconds, from a 20 ms RMS envelope with hysteresis. */
private fun speechSpans(samples: ShortArray): List<DoubleArray> {
    val frame = TARGET_RATE / 50
    val count = samples.size / frame
    if (count == 0) return listOf(doubleArrayOf(0.0, samples.size.toDouble() / TARGET_RATE))

    val db = DoubleArray(count)
    for (i in 0 until count) {
        var sum = 0.0
        for (j in 0 until frame) {
            val value = samples[i * frame + j] / 32768.0
            sum += value * value
        }
        db[i] = 20 * Math.log10(Math.sqrt(sum / frame).coerceAtLeast(1e-9))
    }

    val sorted = db.clone()
    sorted.sort()
    val floor = sorted[(count * 0.2).toInt().coerceIn(0, count - 1)]
    val start = floor + 9
    val stop = floor + 6

    val spans = ArrayList<DoubleArray>()
    var speaking = false
    var startFrame = 0
    var lastLoud = 0
    val hangover = 8 // 160 ms
    val minimum = 6   // 120 ms

    for (i in 0 until count) {
        if (!speaking && db[i] > start) {
            speaking = true
            startFrame = i
            lastLoud = i
        } else if (speaking) {
            if (db[i] > stop) lastLoud = i
            if (i - lastLoud > hangover) {
                if (lastLoud - startFrame >= minimum) {
                    spans.add(doubleArrayOf(startFrame * 0.02, (lastLoud + 1) * 0.02))
                }
                speaking = false
            }
        }
    }
    if (speaking && count - startFrame >= minimum) {
        spans.add(doubleArrayOf(startFrame * 0.02, count * 0.02))
    }

    val merged = ArrayList<DoubleArray>()
    for (span in spans) {
        val last = merged.lastOrNull()
        if (last != null && span[0] - last[1] < 0.25) last[1] = span[1] else merged.add(span)
    }
    return if (merged.isEmpty()) listOf(doubleArrayOf(0.0, samples.size.toDouble() / TARGET_RATE)) else merged
}

/**
 * Lays the words over the voiced time: each word's share is its syllable
 * estimate, and pauses between spans are re-inserted as gaps.
 */
private fun align(text: String, spans: List<DoubleArray>, total: Double): JSONArray {
    val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return JSONArray()

    val weights = words.map { 1.0 + syllables(it) }
    val totalWeight = weights.sum()
    val voiced = spans.sumOf { it[1] - it[0] }
    if (voiced <= 0.0 || total <= 0.0) return JSONArray()

    val result = JSONArray()
    var consumed = 0.0
    var spanIndex = 0
    var spanStart = spans[0][0]
    var spanLength = spans[0][1] - spans[0][0]
    var spanOffset = 0.0

    fun toReal(voiceTime: Double): Double {
        var remaining = voiceTime
        for (span in spans) {
            val length = span[1] - span[0]
            if (remaining <= length) return span[0] + remaining
            remaining -= length
        }
        return spans.last()[1]
    }

    for ((i, word) in words.withIndex()) {
        val from = toReal(consumed / totalWeight * voiced)
        consumed += weights[i]
        val to = toReal(consumed / totalWeight * voiced)
        result.put(JSONObject()
            .put("word", word)
            .put("start", Math.round(from * 1000) / 1000.0)
            .put("end", Math.round(to * 1000) / 1000.0))
    }
    return result
}

private fun syllables(word: String): Int {
    var count = 0
    var previous = false
    for (c in word.lowercase()) {
        val vowel = "aeiouy".indexOf(c) >= 0
        if (vowel && !previous) count++
        previous = vowel
    }
    return count.coerceAtLeast(1)
}

private fun listen(job: Job, descriptor: ParcelFileDescriptor, frameCount: Int, spans: List<DoubleArray>, samples: ShortArray, url: String) {
    main.post {
        val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
        val duration = frameCount.toDouble() / TARGET_RATE

        val listener = object : RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: android.os.Bundle?) = Unit

            override fun onError(error: Int) {
                if (!job.done) {
                    job.result = failJson("Speech recognition failed (code $error)")
                    job.done = true
                }
                descriptor.close()
                recognizer.destroy()
            }

            override fun onPartialResults(partialResults: android.os.Bundle?) {
                partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.let { job.partial.clear(); job.partial.append(it) }
            }

            override fun onResults(results: android.os.Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty().ifBlank { job.partial.toString() }
                job.result = JSONObject()
                    .put("ok", true)
                    .put("text", text)
                    .put("duration", Math.round(duration * 1000) / 1000.0)
                    .put("words", align(text, spans, duration))
                    .toString()
                runCatching { transcriptCache(url).writeText(job.result!!) }
                job.done = true
                descriptor.close()
                recognizer.destroy()
            }
        }

        recognizer.setRecognitionListener(listener)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, descriptor)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, TARGET_RATE)
        }
        recognizer.startListening(intent)

        main.postDelayed({
            if (!job.done) {
                job.result = failJson("Timed out")
                job.done = true
                runCatching { recognizer.cancel() }
                runCatching { descriptor.close() }
            }
        }, 30_000L + (duration * 1_000).toLong())
    }
}

private fun failJson(message: String): String =
    JSONObject().put("ok", false).put("error", message).toString()

/** Single voice-message player, driven from a thread with its own looper. */
private val playerThread: HandlerThread by lazy {
    HandlerThread("voice-transcript-player").apply { start() }
}
private val playerHandler: Handler by lazy { Handler(playerThread.looper) }

private var player: MediaPlayer? = null
@Volatile private var playerReady = false
@Volatile private var playerUrl: String? = null
@Volatile private var playerError: String? = null

/** Runs [block] on the player thread and waits for it to finish. */
private fun onPlayer(block: () -> Unit) {
    val handler = playerHandler
    if (Looper.myLooper() === handler.looper) {
        block()
        return
    }
    val latch = CountDownLatch(1)
    handler.post {
        try {
            block()
        } finally {
            latch.countDown()
        }
    }
    latch.await(3, TimeUnit.SECONDS)
}

private fun voiceFile(url: String): File =
    File(appContext.cacheDir, "voice-" + Integer.toHexString(url.hashCode()) + ".ogg")

/** Downloads if needed, then starts the clip at [from] milliseconds. */
private fun loadPlayer(url: String, from: Long) {
    if (playerUrl == url && playerReady) {
        onPlayer {
            player?.let { media ->
                if (from > 0) runCatching { media.seekTo(from.toInt()) }
                runCatching { media.start() }
            }
        }
        return
    }

    playerUrl = url
    playerReady = false
    playerError = null

    io.execute {
        try {
            val file = voiceFile(url)
            if (!file.isFile || file.length() == 0L) download(url, file)
            onPlayer {
                runCatching { player?.release() }
                player = null
                val media = MediaPlayer()
                media.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                media.setDataSource(file.path)
                media.prepare()
                if (from > 0) media.seekTo(from.toInt())
                media.start()
                player = media
                playerReady = true
            }
        } catch (e: Exception) {
            playerError = e.message ?: e.javaClass.simpleName
            playerReady = false
        }
    }
}

private fun releasePlayer() {
    playerUrl = null
    playerReady = false
    onPlayer {
        runCatching { player?.pause() }
        runCatching { player?.release() }
        player = null
    }
}
