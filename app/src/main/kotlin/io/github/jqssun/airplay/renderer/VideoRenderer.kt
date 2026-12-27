package io.github.jqssun.airplay.renderer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.jqssun.airplay.diag.DiagLog
import io.github.jqssun.airplay.renderer.DecoderSelector.Companion.videoCaps
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

class VideoRenderer(ctx: Context) {

    private val lock = Object()
    private val pipeline = VideoPipeline()
    val selector = DecoderSelector(ctx)
    private var avcDecoder: MediaCodecInfo? = null
    private var hevcDecoder: MediaCodecInfo? = null
    private var requestedFps = 0
    private var maxFps = 0
    private var codec: MediaCodec? = null
    private var displaySurface: Surface? = null
    private var currentH265 = false
    private var videoWidth = 0
    private var videoHeight = 0

    // stats
    @Volatile var fps = 0; private set
    @Volatile var bitrateBps = 0L; private set
    @Volatile var frameCount = 0L; private set
    @Volatile var codecName = ""; private set
    @Volatile var droppedFrames = 0L; private set
    @Volatile var framePacingJitterUs = 0L; private set

    // time from handing a frame to the decoder until its picture is released for display
    @Volatile var decodeLatencyUs = 0L; private set
    val outputPath: String get() = if (codecName.isEmpty()) "" else if (direct) "direct" else "GPU"

    // decoder draws straight to the screen instead of through the GPU: one copy and up to one vsync less
    // per frame, and the only way to show 4K on TVs that limit app graphics to 1080p.
    // some devices give the video plane only to a codec configured on a display surface, so a codec that
    // started without one stays with the pipeline
    var directOutput = false
    @Volatile private var direct = false
    // direct codec that currently draws into the pipeline because there is no display
    private var parked = false
    private val held = ArrayList<Pair<ByteArray, Long>>()
    private var heldH265 = false
    private var heldSince = 0L

    private var output: OutputDrain? = null

    // to go on after a decoder failure, since the sender does not send another keyframe
    private var lastKeyframe: ByteArray? = null
    private var keyframeH265 = false
    private var recovering = false
    private var preferSoftware = false
    private var failures = 0
    private var failuresSince = 0L

    // for the log
    private var decoderWaits = 0
    private var decoderFailures = 0
    private var lastFrameAt = 0L
    private var lastFrameNs = 0L
    private var longestGapMs = 0L
    private var feedThread: Thread? = null

    var enforceSdr = true
    var keyAllowFrameDrop = true
    var scheduledOutputBufferRelease = true
    var benchmarkLog = false
    var benchmarkLogCallback: ((String) -> Unit)? = null
    private var _framesThisSec = 0
    private var _bytesThisSec = 0L
    private var _lastStatReset = 0L
    private val _frameIntervalsNs = LongArray(120)
    private var _frameIntervalIdx = 0
    private var _frameIntervalCount = 0
    private var _lastOutputFrameNs = 0L
    // of the frame being fed; feeding thread, or under the lock
    @Volatile private var arrivedNs = 0L

    fun setResolution(w: Int, h: Int) = synchronized(lock) {
        if (w == videoWidth && h == videoHeight) return@synchronized
        videoWidth = w
        videoHeight = h
        pipeline.setVideoSize(w, h)
        stopCodec()
        // of the old size
        _forgetKeyframe()
    }

    // never restarts the codec: a sender only sends a new keyframe when it reconnects
    fun setSurface(surface: Surface) = synchronized(lock) {
        // same surface means a resize, which the system scales by itself in direct mode
        val moved = surface !== displaySurface
        displaySurface = surface
        if (!direct) pipeline.setDisplaySurface(surface)
        else if (moved || parked) _showDirect(surface)
        if (codec == null && held.isEmpty() && recovering) lastKeyframe?.let {
            held += it to lastFrameNs + KEYFRAME_LEAD_NS
            heldH265 = keyframeH265
            recovering = false
        }
        // an idle sender may not send another frame, so the held ones cannot wait for it.
        // off this (main) thread: starting a codec takes a while
        if (held.isNotEmpty()) thread(name = "AirPlayVideoStart") {
            synchronized(lock) { if (codec == null && held.isNotEmpty()) _startHeld() }
        }
    }

    fun clearSurface(surface: Surface) = synchronized(lock) {
        if (displaySurface !== surface) return@synchronized
        displaySurface = null
        // no display: keep decoding into the pipeline so that references stay intact
        if (!direct) pipeline.setDisplaySurface(null)
        else if (!parked && !_park()) _codecFailed("decoder refused to leave the screen", screen = true)
    }

    private fun _park(): Boolean = _redirect(pipeline.inputSurface).also { if (it) parked = true }

    private fun _showDirect(surface: Surface) {
        if (_redirect(surface)) {
            parked = false
        } else if (parked || _park()) {
            // still decoding, only the way to the screen changes
            direct = false
            parked = false
            pipeline.setDisplaySurface(surface)
        } else _codecFailed("decoder refused the new screen", screen = true)
    }

    private fun _redirect(target: Surface?): Boolean {
        val c = codec ?: return false
        return try {
            c.setOutputSurface(target ?: return false)
            true
        } catch (e: Exception) {
            Log.w(TAG, "codec refused the new surface", e)
            false
        }
    }

    fun selectDecoders(w: Int, h: Int, fps: Int, h265: Boolean?): Boolean = synchronized(lock) {
        avcDecoder = selector.avc()
        hevcDecoder = if (h265 != false) selector.hevc(avcDecoder, w, h, fps, force = h265 == true) else null
        requestedFps = fps
        maxFps = fps
        Log.i(TAG, "decoders: avc=${avcDecoder?.name} hevc=${hevcDecoder?.name}")
        hevcDecoder != null
    }

    // unknown limits default to 1080p
    fun maxResolution(): Pair<Int, Int> =
        listOfNotNull(avcDecoder?.let { it to DecoderSelector.AVC }, hevcDecoder?.let { it to DecoderSelector.HEVC })
            .map { (info, mime) ->
                runCatching { info.videoCaps(mime).let { it.supportedWidths.upper to it.supportedHeights.upper } }
                    .getOrDefault(1920 to 1080)
            }
            .reduceOrNull { (w1, h1), (w2, h2) -> minOf(w1, w2) to minOf(h1, h2) } ?: (1920 to 1080)

    // largest size with the same shape that the decoders can keep up with; never below 1080p, since
    // some vendors under-report
    fun sustainable(w: Int, h: Int, fps: Int): Pair<Int, Int> = synchronized(lock) {
        val rate = fps.coerceAtMost(SAFE_FPS)
        val short = minOf(w, h)
        if (short <= MIN_AUTO_SHORT_SIDE || _allCanMeet(w, h, rate)) return@synchronized w to h
        val sizes = AUTO_SHORT_SIDES.filter { it < short }.map { side ->
            // decoders want even sizes
            (w.toLong() * side / short).toInt() / 2 * 2 to (h.toLong() * side / short).toInt() / 2 * 2
        }
        (sizes.firstOrNull { (sw, sh) -> _allCanMeet(sw, sh, rate) } ?: sizes.last())
            .also { Log.i(TAG, "decoder cannot sustain ${w}x$h at $rate fps, asking for ${it.first}x${it.second}") }
    }

    private fun _allCanMeet(w: Int, h: Int, fps: Int) =
        listOfNotNull(avcDecoder?.let { it to DecoderSelector.AVC }, hevcDecoder?.let { it to DecoderSelector.HEVC })
            .all { (info, mime) -> selector.canMeet(info, mime, w, h, fps) }

    // strict decoders refuse to start above their rate limit, which leaves the screen black
    fun limitFps(w: Int, h: Int): Int = synchronized(lock) {
        val supported = requestedFps <= SAFE_FPS || _allCanMeet(w, h, requestedFps)
        maxFps = if (supported) requestedFps else SAFE_FPS
        if (!supported) Log.w(TAG, "decoder cannot do ${w}x$h at $requestedFps fps, using $maxFps")
        maxFps
    }

    // codec per mirror session; pipeline persists across sessions
    fun startSession() = synchronized(lock) { _resetStats() }

    fun stopSession() = synchronized(lock) {
        stopCodec()
        _forgetKeyframe()
        preferSoftware = false
        failures = 0
    }

    private fun _forgetKeyframe() {
        lastKeyframe = null
        recovering = false
    }

    private fun _resetStats() {
        fps = 0; bitrateBps = 0; frameCount = 0; codecName = ""
        droppedFrames = 0; framePacingJitterUs = 0; decodeLatencyUs = 0
        _framesThisSec = 0; _bytesThisSec = 0
        decoderWaits = 0; decoderFailures = 0; lastFrameAt = 0; longestGapMs = 0
    }

    private fun _updateStats(size: Int) {
        val now = System.currentTimeMillis()
        if (now - _lastStatReset >= 1000) {
            fps = _framesThisSec
            bitrateBps = _bytesThisSec * 8
            framePacingJitterUs = _computeFramePacingJitterUs()
            _framesThisSec = 0
            _bytesThisSec = 0
            _lastStatReset = now
            if (benchmarkLog) _emitBenchmarkLine()
        }
        _framesThisSec++
        _bytesThisSec += size
        frameCount++
    }

    private fun _emitBenchmarkLine() {
        val msg = "fps=$fps bitrate=${bitrateBps / 1000}kbps " +
            "jitter=${framePacingJitterUs}us frames=$frameCount " +
            "dropped=$droppedFrames decode=${decodeLatencyUs}us out=$outputPath codec=$codecName " +
            "res=${videoWidth}x${videoHeight}"
        Log.i(BENCH_TAG, msg)
        benchmarkLogCallback?.invoke(msg)
    }

    // called on the thread that receives the stream. while the decoder is busy this waits instead of
    // dropping: later frames refer to a dropped one, so the picture would stay damaged, while a sender
    // whose data is not taken lowers its own rate
    fun feedFrame(data: ByteArray, ntpTimeNs: Long, isH265: Boolean) {
        if (Thread.currentThread() !== feedThread) {
            feedThread = Thread.currentThread()
            _raisePriority()
        }
        synchronized(lock) {
            _updateStats(data.size)
            _notePause()
        }
        arrivedNs = System.nanoTime()
        var since = 0L
        while (true) {
            synchronized(lock) {
                try {
                    if (_offer(data, ntpTimeNs, isH265)) return
                } catch (e: Exception) {
                    _codecFailed("decoder error", e)
                    // the frame goes to the new decoder, which starts from the last keyframe
                    if (!recovering) return
                }
                val now = SystemClock.elapsedRealtime()
                if (since == 0L) {
                    since = now
                    decoderWaits++
                } else if (now - since > INPUT_STUCK_MS) {
                    _codecFailed("decoder took no input for ${now - since} ms")
                    since = 0L
                }
            }
            // outside the lock, which the main thread needs for the surface
            Thread.sleep(INPUT_POLL_MS)
        }
    }

    // false if the decoder has no room yet
    private fun _offer(data: ByteArray, ntpTimeNs: Long, isH265: Boolean): Boolean {
        if (videoWidth == 0 || videoHeight == 0) return true
        // while decoding, a look at the start is enough, where keyframes carry their headers: reading
        // every byte of every frame is not free
        val key = _isKeyframe(data, isH265, if (codec == null) data.size else KEYFRAME_SCAN_BYTES)
        lastFrameNs = ntpTimeNs
        if (key) {
            lastKeyframe = data
            keyframeH265 = isH265
        }
        if (output?.failed == true) _codecFailed("decoder output failed")
        output?.stuckFor()?.let { _codecFailed("decoder showed nothing for $it ms") }

        val c = codec
        if (c != null && isH265 == currentH265) {
            val idx = c.dequeueInputBuffer(0)
            if (idx < 0) return false
            _queue(c, idx, data, ntpTimeNs)
            return true
        }

        if (held.isNotEmpty() && isH265 != heldH265) held.clear()
        if (held.isEmpty()) {
            if (c != null) stopCodec()
            if (!key) {
                // a sender only sends a new keyframe when it reconnects. after a decoder failure the last
                // one is the best there is: the picture has errors until it changes, but it is not frozen
                val old = lastKeyframe?.takeIf { recovering && keyframeH265 == isH265 } ?: return true
                held += old to ntpTimeNs - KEYFRAME_LEAD_NS
            }
            recovering = false
            heldSince = SystemClock.elapsedRealtime()
            heldH265 = isH265
        }
        held += data to ntpTimeNs
        // the screen for a new session opens just after its first frame
        val waiting = directOutput && displaySurface?.isValid != true &&
            SystemClock.elapsedRealtime() - heldSince < DISPLAY_WAIT_MS
        if (!waiting) _startHeld()
        return true
    }

    private fun _startHeld() {
        val frames = held.toList()
        held.clear()
        try {
            startCodec(heldH265)
            val c = codec ?: return
            frames.forEach { (d, t) ->
                val idx = c.dequeueInputBuffer(START_WAIT_US)
                check(idx >= 0) { "no input buffer after start" }
                _queue(c, idx, d, t)
            }
        } catch (e: Exception) {
            _codecFailed("decoder did not start", e)
        }
    }

    private fun _queue(c: MediaCodec, idx: Int, data: ByteArray, ntpTimeNs: Long) {
        val buf = c.getInputBuffer(idx) ?: error("no input buffer")
        buf.clear()
        if (data.size > buf.remaining()) {
            // give the buffer back empty; the frame is lost
            c.queueInputBuffer(idx, 0, 0, ntpTimeNs / 1000, 0)
            droppedFrames++
            DiagLog.log("Frame of ${data.size} bytes does not fit the decoder's ${buf.capacity()}, dropped")
            return
        }
        buf.put(data)
        output?.queued(ntpTimeNs / 1000)
        c.queueInputBuffer(idx, 0, data.size, ntpTimeNs / 1000, 0)
    }

    // a refused screen says nothing about how well the decoder decodes
    private fun _codecFailed(why: String, e: Exception? = null, screen: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (now - failuresSince > FAILURE_WINDOW_MS) {
            failuresSince = now
            failures = 0
        }
        if (!screen) failures++
        decoderFailures++
        val name = codecName
        stopCodec()
        recovering = failures <= MAX_FAILURES
        if (failures >= 2) preferSoftware = true
        val next = when {
            !recovering -> "giving up until the sender reconnects"
            preferSoftware -> "restarting with a software decoder"
            else -> "restarting it"
        }
        val msg = "Video problem: $why ($name, failure $failures), $next"
        if (e == null) { Log.w(TAG, msg); DiagLog.log(msg) } else DiagLog.error(msg, e)
    }

    // a still screen also pauses the stream, so this alone is not an error
    private fun _notePause() {
        val now = SystemClock.elapsedRealtime()
        val gap = now - lastFrameAt
        if (lastFrameAt > 0 && gap > longestGapMs) longestGapMs = gap
        lastFrameAt = now
    }

    fun decoders() = "H.264 ${avcDecoder?.name}, H.265 ${hevcDecoder?.name}"

    fun summary(): String = "${videoWidth}x$videoHeight, $frameCount frames, $codecName via $outputPath, " +
        "decode ${decodeLatencyUs / 1000} ms, dropped $droppedFrames, waited for decoder $decoderWaits times, " +
        "decoder failures $decoderFailures, longest pause $longestGapMs ms"

    private fun _isKeyframe(data: ByteArray, isH265: Boolean, limit: Int): Boolean {
        if (data.size < 5) return false
        var i = 0
        while (i <= minOf(data.size, limit) - 5) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                val key = if (isH265) {
                    val type = (data[i + 4].toInt() shr 1) and 0x3F
                    type == 19 || type == 20 || type == 21 || type == 32 || type == 33
                } else {
                    val type = data[i + 4].toInt() and 0x1F
                    type == 5 || type == 7
                }
                if (key) return true
            }
            i++
        }
        return false
    }

    private fun startCodec(h265: Boolean) {
        pipeline.start()
        pipeline.setVideoSize(videoWidth, videoHeight)
        currentH265 = h265
        val mime = if (h265) DecoderSelector.HEVC else DecoderSelector.AVC
        val info = (if (preferSoftware) selector.software(mime, videoWidth, videoHeight) else null)
            ?: (if (h265) hevcDecoder else avcDecoder) ?: error("no decoder selected for $mime")

        val screen = displaySurface?.takeIf { directOutput && it.isValid }
        if (screen != null) {
            pipeline.detachDisplay()
            try {
                _startWithLadder(info, mime, screen, h265)
                direct = true
                parked = false
                Log.i(TAG, "Video codec started on the display: $mime ${videoWidth}x${videoHeight} ($codecName)")
                return
            } catch (e: Exception) {
                Log.w(TAG, "direct output failed, using the pipeline", e)
                pipeline.setDisplaySurface(screen)
            }
        }
        val s = pipeline.inputSurface ?: return
        try {
            _startWithLadder(info, mime, s, h265)
        } catch (e: Exception) {
            // strict hw decoders reject configs beyond their real limits
            val sw = selector.software(mime, videoWidth, videoHeight) ?: throw e
            Log.w(TAG, "Hardware decoder failed, trying software fallback", e)
            _startWithLadder(sw, mime, s, h265)
        }
        Log.i(TAG, "Video codec started: $mime ${videoWidth}x${videoHeight} ($codecName)")
    }

    private fun _startWithLadder(info: MediaCodecInfo, mime: String, s: Surface, h265: Boolean) {
        var tryNum = 0
        while (true) {
            val format = _format(mime, info)
            val more = selector.lowLatencyOptions(format, info, mime, tryNum)
            try {
                _startDecoder(MediaCodec.createByCodecName(info.name), format, s, h265)
                return
            } catch (e: Exception) {
                if (!more) throw e
                Log.w(TAG, "configure try $tryNum failed: $format", e)
                tryNum++
            }
        }
    }

    private fun _format(mime: String, info: MediaCodecInfo) = MediaFormat.createVideoFormat(mime, videoWidth, videoHeight).apply {
        setInteger(MediaFormat.KEY_FRAME_RATE, maxFps)
        if (selector.adaptive(info, mime)) {
            setInteger(MediaFormat.KEY_MAX_WIDTH, videoWidth)
            setInteger(MediaFormat.KEY_MAX_HEIGHT, videoHeight)
        }
        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(videoWidth * videoHeight * 3 / 4, 1024 * 1024))
        if (enforceSdr) {
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, if (keyAllowFrameDrop) 1 else 0)
        }
    }

    private fun _startDecoder(c: MediaCodec, format: MediaFormat, surface: Surface, h265: Boolean) {
        try {
            c.configure(format, surface, null, 0)
            c.start()
        } catch (e: Exception) {
            try { c.release() } catch (_: Exception) {}
            throw e
        }
        codec = c
        output = OutputDrain(c, onScreen = surface === displaySurface).also { it.start() }
        codecName = (if (h265) "H.265" else "H.264") + " (${c.name})"
    }

    private fun stopCodec() {
        // before the codec goes away, and before the state it shares is reset
        output?.stop()
        output = null
        _frameIntervalIdx = 0
        _frameIntervalCount = 0
        _lastOutputFrameNs = 0L
        codec?.let {
            // a failed codec refuses to stop, but still has to give its hardware back
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        codec = null
        held.clear()
        if (direct) {
            direct = false
            parked = false
            pipeline.forgetFrame()
            displaySurface?.let(pipeline::setDisplaySurface)
        }
    }

    // shows every picture as soon as the decoder has it. polling from feedFrame instead would hold each one
    // back until the next frame arrives, and the last one indefinitely, since an idle sender sends nothing.
    // never takes the renderer lock, so a feed waiting for an input buffer cannot stall it
    private inner class OutputDrain(private val c: MediaCodec, private val onScreen: Boolean) {
        @Volatile private var stopping = false
        @Volatile var failed = false; private set
        private val clock = if (scheduledOutputBufferRelease) PlayoutClock(SMOOTH_NS) else null
        private val worker = Thread({ _run() }, "AirPlayVideoOut")

        // when recent frames went in, by pts
        private val ptsUs = LongArray(LATENCY_SLOTS)
        private val inNs = LongArray(LATENCY_SLOTS)
        private val cameNs = LongArray(LATENCY_SLOTS)
        private var slot = 0

        fun start() = worker.start()

        fun stop() {
            stopping = true
            worker.join()
        }

        // frames taken since the last picture came out, and when the first of them went in
        private var unshown = 0
        private var unshownSince = 0L

        fun stuckFor(): Long? = synchronized(ptsUs) {
            (SystemClock.elapsedRealtime() - unshownSince)
                .takeIf { unshown >= OUTPUT_STUCK_FRAMES && it > OUTPUT_STUCK_MS }
        }

        fun queued(pts: Long) = synchronized(ptsUs) {
            if (unshown++ == 0) unshownSince = SystemClock.elapsedRealtime()
            ptsUs[slot] = pts
            inNs[slot] = System.nanoTime()
            cameNs[slot] = arrivedNs
            slot = (slot + 1) % LATENCY_SLOTS
        }

        private fun _run() {
            _raisePriority()
            val info = MediaCodec.BufferInfo()
            try {
                while (!stopping) {
                    // wakes as soon as a picture is ready; the timeout only bounds stop()
                    val idx = c.dequeueOutputBuffer(info, DRAIN_WAIT_US)
                    if (idx >= 0) _show(idx, info.presentationTimeUs)
                }
            } catch (e: Exception) {
                if (stopping) return
                Log.w(TAG, "Decoder output failed", e)
                failed = true
            }
        }

        private fun _show(idx: Int, pts: Long) {
            _recordLatency(pts)
            clock?.let { clock ->
                val came = synchronized(ptsUs) { ptsUs.indexOf(pts).let { if (it < 0) 0L else cameNs[it] } }
                if (came != 0L) _waitUntil(clock.dueNs(pts * 1000, came))
            }
            _recordOutputFrameTime()
            if (onScreen) {
                // due now: if two land in one vsync the system shows the newer one instead of queueing both
                c.releaseOutputBuffer(idx, System.nanoTime())
            } else {
                c.releaseOutputBuffer(idx, true)
            }
        }

        // waiting here rather than handing pictures over early: the GPU path shows whatever is newest
        private fun _waitUntil(due: Long) {
            while (!stopping) {
                val left = due - System.nanoTime()
                if (left <= 0) return
                LockSupport.parkNanos(left.coerceAtMost(MAX_PARK_NS))
            }
        }

        private fun _recordLatency(pts: Long) {
            val since = synchronized(ptsUs) {
                unshown = 0
                val i = ptsUs.indexOf(pts)
                if (i < 0) return
                inNs[i]
            }
            if (since == 0L) return
            val us = (System.nanoTime() - since) / 1000
            decodeLatencyUs = if (decodeLatencyUs == 0L) us else (decodeLatencyUs * 15 + us) / 16
        }
    }

    private fun _raisePriority() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
    }

    fun release() = synchronized(lock) {
        stopCodec()
        pipeline.release()
        _resetStats()
    }

    private fun _recordOutputFrameTime() {
        val now = System.nanoTime()
        if (_lastOutputFrameNs > 0) {
            _frameIntervalsNs[_frameIntervalIdx % _frameIntervalsNs.size] = now - _lastOutputFrameNs
            _frameIntervalIdx++
            _frameIntervalCount++
        }
        _lastOutputFrameNs = now
    }

    private fun _computeFramePacingJitterUs(): Long {
        val count = _frameIntervalCount.coerceAtMost(_frameIntervalsNs.size)
        if (count < 2) return 0

        var sum = 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val interval = _frameIntervalsNs[i].toDouble()
            sum += interval
            sumSq += interval * interval
        }
        val mean = sum / count
        val variance = (sumSq / count) - (mean * mean)
        return (kotlin.math.sqrt(variance.coerceAtLeast(0.0)) / 1000.0).toLong()
    }

    companion object {
        private const val TAG = "VideoRenderer"
        private const val BENCH_TAG = "BENCHMARK"
        private const val SAFE_FPS = 60
        // covers most Wi-Fi delays, and few enough pictures for a decoder to hold
        private const val SMOOTH_NS = 80_000_000L
        private const val MAX_PARK_NS = 10_000_000L
        private const val INPUT_POLL_MS = 2L
        private const val INPUT_STUCK_MS = 2_000L
        private const val OUTPUT_STUCK_MS = 3_000L
        // more than any decoder keeps for itself
        private const val OUTPUT_STUCK_FRAMES = 60
        private const val START_WAIT_US = 1_000_000L
        private const val KEYFRAME_LEAD_NS = 1_000_000L
        private const val KEYFRAME_SCAN_BYTES = 1024
        private const val MAX_FAILURES = 5
        private const val FAILURE_WINDOW_MS = 60_000L
        private const val DISPLAY_WAIT_MS = 1500L
        private const val DRAIN_WAIT_US = 20_000L
        private const val LATENCY_SLOTS = 64
        private const val MIN_AUTO_SHORT_SIDE = 1080
        private val AUTO_SHORT_SIDES = listOf(1440, 1200, MIN_AUTO_SHORT_SIDE)
    }
}
