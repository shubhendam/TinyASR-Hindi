package com.example.tg_asr

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var ramText: TextView
    private lateinit var pssText: TextView
    private lateinit var modelInfo: TextView
    private lateinit var action: Button
    private lateinit var status: TextView
    private lateinit var scroll: ScrollView
    private lateinit var transcript: TextView

    private val main = Handler(Looper.getMainLooper())

    // Every tinyasr call runs on this one thread (tinyasr objects are not thread-safe). It is pinned to the big cores
    // before the model loads, and tinyasr's helper threads inherit that.
    private val engineThread = HandlerThread("tinyasr").apply { start() }
    private val engine = Handler(engineThread.looper)

    // RAM figures once a second. Reading PSS walks /proc/self/smaps, so it stays off the UI thread.
    private val statsThread = HandlerThread("stats").apply { start() }
    private val stats = Handler(statsThread.looper)

    private enum class State { IDLE, LOADING, READY, LISTENING }

    private var state = State.IDLE

    // engine thread only
    private var models = 0L
    private var session = 0L
    private var pushed = 0L // samples pushed into the current session
    private var lastCapturedAt = 0L // when the last pushed block left the microphone (elapsedRealtime ms)
    private var pushCount = 0 // per-session push stats, logged at Stop
    private var pushTotalMs = 0.0
    private var pushMaxMs = 0.0

    // microphone
    @Volatile private var recording = false
    private var recorder: Thread? = null

    // UI thread only: the transcript
    private val done = SpannableStringBuilder() // finished sentences, each with its timing line
    private val line = ArrayList<TinyAsr.Word>() // final words of the sentence being spoken
    private var live: List<TinyAsr.Word> = emptyList() // live words, not final yet (shown grey)
    private var lineComputeMs = 0.0 // push time spent since the last sentence ended
    private val lineEou = ArrayList<TinyAsr.Eou>() // end-of-turn checks since the last sentence ended (for the log)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ramText = findViewById(R.id.ram)
        pssText = findViewById(R.id.pss)
        modelInfo = findViewById(R.id.modelInfo)
        action = findViewById(R.id.action)
        status = findViewById(R.id.status)
        scroll = findViewById(R.id.scroll)
        transcript = findViewById(R.id.transcript)

        fitBetweenSystemBars(findViewById(R.id.root))
        action.setOnClickListener {
            when (state) {
                State.IDLE -> loadModel()
                State.READY -> startListening()
                State.LISTENING -> stopListening()
                State.LOADING -> Unit
            }
        }
        setState(State.IDLE)
    }

    // ---- layout between the status bar and the navigation bar ----

    /** Android 15+ draws apps edge-to-edge: pad the content by the bars (and a display cutout) plus 16 dp. */
    private fun fitBetweenSystemBars(root: View) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(pad + b.left, pad + b.top, pad + b.right, pad + b.bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    pad + insets.systemWindowInsetLeft, pad + insets.systemWindowInsetTop,
                    pad + insets.systemWindowInsetRight, pad + insets.systemWindowInsetBottom,
                )
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }
    }

    // ---- RAM: device used / total, and this app's PSS ----

    private val statsTick = object : Runnable {
        override fun run() {
            val am = getSystemService(ActivityManager::class.java)
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val usedMb = ((mi.totalMem - mi.availMem) / MB).toInt()
            val totalMb = (mi.totalMem / MB).toInt()
            val pssMb = (Debug.getPss() / 1024).toInt() // KB -> MB
            main.post {
                ramText.text = getString(R.string.ram, usedMb, totalMb)
                pssText.text = getString(R.string.pss, pssMb)
            }
            stats.postDelayed(this, 1000)
        }
    }

    override fun onStart() {
        super.onStart()
        stats.post(statsTick)
    }

    override fun onStop() {
        stats.removeCallbacks(statsTick)
        if (state == State.LISTENING) stopListening()
        super.onStop()
    }

    // ---- model ----

    private fun loadModel() {
        setState(State.LOADING)
        engine.post {
            TinyAsr.nativePinBigCores() // runs on the fastest core(s)
            val threads = 1 // single thread on purpose
            val pss0 = Debug.getPss()
            val heap0 = Debug.getNativeHeapAllocatedSize()
            val t0 = SystemClock.elapsedRealtime()
            try {
                models = TinyAsr.nativeLoad(assets, TinyAsr.ASR_ASSET, TinyAsr.VAD_ASSET, threads)
                val ms = SystemClock.elapsedRealtime() - t0
                val pssMb = ((Debug.getPss() - pss0) / 1024).toInt()
                val heapMb = ((Debug.getNativeHeapAllocatedSize() - heap0) / MB).toInt()
                Log.i(TAG, "loaded in $ms ms, PSS +$pssMb MB, native heap +$heapMb MB, $threads threads")
                main.post {
                    modelInfo.text = getString(R.string.model_loaded, ms.toInt(), pssMb, heapMb, threads)
                    setState(State.READY)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "load failed", e)
                main.post {
                    modelInfo.text = getString(R.string.load_failed, e.message)
                    setState(State.IDLE)
                }
            }
        }
    }

    // ---- listening ----

    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            TinyAsr.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val rec = try {
            // VOICE_RECOGNITION: raw-ish input (no AGC / noise suppression), like the web demo's microphone settings
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, TinyAsr.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, TinyAsr.SAMPLE_RATE * 2),
            )
        } catch (e: SecurityException) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            showStatus(getString(R.string.mic_error))
            return
        }

        // no transcript reset here: the previous session's finish events are still queued on the engine and must land
        // first (they finish its last sentence and clear the live words)
        engine.post {
            try {
                session = TinyAsr.nativeSessionNew(
                    models, TinyAsr.LANG, TinyAsr.VAD_ON, TinyAsr.VAD_OFF, TinyAsr.END_SILENCE_MS,
                )
                Log.i(
                    TAG, "session start: lang=${TinyAsr.LANG} vad_on=${TinyAsr.VAD_ON} vad_off=${TinyAsr.VAD_OFF} " +
                        "end_silence=${TinyAsr.END_SILENCE_MS}ms"
                )
                pushed = 0
                pushCount = 0
                pushTotalMs = 0.0
                pushMaxMs = 0.0
            } catch (e: Throwable) {
                Log.e(TAG, "session failed", e)
                main.post {
                    showStatus(getString(R.string.error, e.message))
                    if (state == State.LISTENING) stopListening()
                }
            }
        }

        recording = true
        rec.startRecording()
        recorder = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ShortArray(BLOCK)
            while (recording) {
                val n = rec.read(buf, 0, BLOCK)
                if (n < 0) break
                if (n == 0) continue
                val capturedAt = SystemClock.elapsedRealtime()
                val pcm = FloatArray(n) { buf[it] / 32768f }
                engine.post { push(pcm, capturedAt) }
            }
            rec.stop()
            rec.release()
        }, "mic").apply { start() }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showStatus(getString(R.string.listening))
        setState(State.LISTENING)
    }

    /** Engine thread: one 40 ms block into tinyasr. */
    private fun push(pcm: FloatArray, capturedAt: Long) {
        if (session == 0L) return
        val t0 = System.nanoTime()
        val json = TinyAsr.nativePush(session, pcm, pcm.size)
        val ms = (System.nanoTime() - t0) / 1e6
        pushed += pcm.size
        lastCapturedAt = capturedAt
        pushCount++
        pushTotalMs += ms
        if (ms > pushMaxMs) pushMaxMs = ms
        val ev = TinyAsr.parse(json)
        val audioNow = pushed.toDouble() / TinyAsr.SAMPLE_RATE
        main.post { onEvents(ev, ms, audioNow, capturedAt, final = false) }
    }

    private fun stopListening() {
        recording = false
        recorder?.join() // its last block is queued on the engine before finish below
        recorder = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine.post {
            if (session == 0L) return@post
            val t0 = System.nanoTime()
            val json = TinyAsr.nativeFinish(session)
            val ms = (System.nanoTime() - t0) / 1e6
            val ev = TinyAsr.parse(json)
            TinyAsr.nativeSessionFree(session)
            session = 0
            val audioNow = pushed.toDouble() / TinyAsr.SAMPLE_RATE
            val capturedAt = lastCapturedAt
            Log.i(
                TAG, String.format(
                    Locale.US,
                    "session: audio=%.1fs pushes=%d compute=%dms avg_push=%.1fms max_push=%dms rtf=%.3f finish=%dms",
                    audioNow, pushCount, pushTotalMs.toInt(), if (pushCount > 0) pushTotalMs / pushCount else 0.0,
                    pushMaxMs.toInt(), if (audioNow > 0) pushTotalMs / 1000 / audioNow else 0.0, ms.toInt(),
                )
            )
            main.post { onEvents(ev, ms, audioNow, capturedAt, final = true) }
        }
        showStatus(null)
        setState(State.READY)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else showStatus(getString(R.string.mic_denied))
    }

    // ---- transcript ----

    /**
     * UI thread. A sentence is finished when tinyasr commits words and nothing live is left (it ends a sentence after
     * ~0.5 s of silence, with its end-of-turn head), or at Stop (finish). Timing shown under each sentence:
     *  - after you stopped: from the end of the last word to the text on screen. The audio heard after that word,
     *    plus how long that block waited in the queue and took to decode.
     *  - final pass: the push (or finish) that produced the final text: tinyasr's full-context second pass.
     *  - compute: all push time spent on this sentence.
     */
    private fun onEvents(ev: TinyAsr.Events, ms: Double, audioNow: Double, capturedAt: Long, final: Boolean) {
        lineComputeMs += ms
        lineEou += ev.eou
        line += ev.committed
        ev.partial?.let { live = it }
        if (final) live = emptyList()
        val finished = line.isNotEmpty() && (final || (ev.committed.isNotEmpty() && live.isEmpty()))
        if (finished) {
            val first = line.first()
            val last = line.last()
            val afterStopMs = (audioNow - last.end) * 1000 + (SystemClock.elapsedRealtime() - capturedAt)
            val speechS = (last.end - first.start).coerceAtLeast(0f)
            val text = TinyAsr.join(line)
            // end-of-turn checks (time:probability); empty for a model without the head, like hi-mr-ur.tzf
            val eouLog = lineEou.filter { it.at >= last.end }
                .joinToString(",") { String.format(Locale.US, "%.2f:%.2f", it.at, it.p) }
            Log.i(
                TAG, String.format(
                    Locale.US,
                    "sentence: after_stop=%dms final_pass=%dms speech=%.2fs compute=%dms rtf=%.3f eou=[%s]%s text=\"%s\"",
                    afterStopMs.toInt(), ms.toInt(), speechS, lineComputeMs.toInt(),
                    if (speechS > 0) lineComputeMs / 1000 / speechS else 0.0, eouLog, if (final) " (at stop)" else "",
                    text,
                )
            )
            lineEou.clear()
            if (done.isNotEmpty()) done.append("\n\n")
            done.append(text)
            done.append('\n')
            val start = done.length
            done.append(
                getString(
                    R.string.timing, afterStopMs.toInt(), ms.toInt(), speechS, lineComputeMs.toInt(),
                )
            )
            done.setSpan(RelativeSizeSpan(0.6f), start, done.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            done.setSpan(ForegroundColorSpan(getColor(R.color.muted)), start, done.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            line.clear()
            lineComputeMs = 0.0
        }
        if (ev.committed.isNotEmpty() || ev.partial != null || final) render()
    }

    private fun render() {
        val sb = SpannableStringBuilder(done)
        if (line.isNotEmpty() || live.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            val current = TinyAsr.join(line)
            val withLive = TinyAsr.join(live, StringBuilder(current))
            sb.append(withLive)
            val liveStart = sb.length - (withLive.length - current.length)
            if (liveStart < sb.length) {
                sb.setSpan(ForegroundColorSpan(getColor(R.color.live)), liveStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        transcript.text = sb
        scroll.post { scroll.scrollTo(0, transcript.height) }
    }

    // ---- state ----

    private fun setState(s: State) {
        state = s
        action.isEnabled = s != State.LOADING
        action.setText(
            when (s) {
                State.IDLE -> R.string.load_model
                State.LOADING -> R.string.loading
                State.READY -> R.string.start_listening
                State.LISTENING -> R.string.stop_listening
            }
        )
    }

    private fun showStatus(text: String?) {
        status.text = text
        status.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    override fun onDestroy() {
        recording = false
        recorder?.join()
        stats.removeCallbacksAndMessages(null)
        statsThread.quitSafely()
        engine.post {
            if (session != 0L) TinyAsr.nativeSessionFree(session)
            if (models != 0L) TinyAsr.nativeFree(models)
            session = 0
            models = 0
        }
        engineThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TinyAsrHindi"
        private const val REQ_MIC = 1
        private const val BLOCK = 640 // 40 ms at 16 kHz, the block size the web demo pushes
        private const val MB = 1024L * 1024L
    }
}
