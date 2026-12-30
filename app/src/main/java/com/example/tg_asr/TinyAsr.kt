package com.example.tg_asr

import android.content.res.AssetManager
import org.json.JSONArray

/** Kotlin side of tgasr_jni.c. Call everything from one thread: tinyasr objects are not thread-safe. */
object TinyAsr {
    const val SAMPLE_RATE = 16_000
    const val ASR_ASSET = "hi-mr-ur.tzf"
    const val VAD_ASSET = "silero_vad.onnx"

    /** Hindi with inline English in Latin letters (code-mixed). "hi-Deva" would force pure Devanagari. */
    const val LANG = "hi"

    /** Silero VAD speech thresholds: speech starts above ON, ends at or below OFF (the model's own: 0.5 / 0.35). */
    const val VAD_ON = 0.5f
    const val VAD_OFF = 0.35f

    /**
     * Silence that ends a sentence. hi-mr-ur.tzf has no end-of-turn head, so tinyasr's default is a fixed 1600 ms.
     * Shorter = text final sooner, but a pause this long mid-sentence splits it. tinyasr itself finalizes after
     * 480 ms when a model has the head.
     */
    const val END_SILENCE_MS = 600

    init {
        System.loadLibrary("tgasr")
    }

    @JvmStatic external fun nativePinBigCores(): Int
    @JvmStatic external fun nativeLoad(assets: AssetManager, asr: String, vad: String, threads: Int): Long
    @JvmStatic external fun nativeFree(models: Long)
    @JvmStatic external fun nativeSessionNew(
        models: Long, lang: String, vadOn: Float, vadOff: Float, endSilenceMs: Int,
    ): Long
    @JvmStatic external fun nativePush(session: Long, pcm: FloatArray, n: Int): ByteArray?
    @JvmStatic external fun nativeFinish(session: Long): ByteArray?
    @JvmStatic external fun nativeSessionFree(session: Long)

    class Word(val text: String, val start: Float, val end: Float, val join: Boolean)

    /** End-of-turn head at a pause: [at] s into the session, [p] > 0.5 = the sentence ends. */
    class Eou(val at: Float, val p: Float)

    /** What one push / finish returned. [partial] is null when the live words did not change. */
    class Events(val committed: List<Word>, val partial: List<Word>?, val eou: List<Eou>)

    fun parse(json: ByteArray?): Events {
        val committed = ArrayList<Word>()
        var partial: List<Word>? = null
        val eou = ArrayList<Eou>()
        if (json == null || json.isEmpty()) return Events(committed, null, eou)
        val arr = JSONArray(String(json, Charsets.UTF_8))
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            when (e.getString("type")) {
                // final words: appended, never change; the live words they came from are gone
                "commit" -> {
                    committed += words(e.getJSONArray("words"))
                    partial = emptyList()
                }
                // live words of the open sentence: replace the previous partial
                "partial" -> partial = words(e.getJSONArray("open")) + words(e.getJSONArray("tail"))
                "eou" -> eou += Eou(e.getDouble("at").toFloat(), e.getDouble("p").toFloat())
            }
        }
        return Events(committed, partial, eou)
    }

    private fun words(a: JSONArray): List<Word> = List(a.length()) { i ->
        val w = a.getJSONObject(i)
        Word(w.getString("text"), w.getDouble("start").toFloat(), w.getDouble("end").toFloat(), w.optBoolean("join"))
    }

    /** Words to text: a space before each one unless it is joined to the one before. */
    fun join(words: List<Word>, sb: StringBuilder = StringBuilder()): StringBuilder {
        for (w in words) {
            if (sb.isNotEmpty() && !w.join) sb.append(' ')
            sb.append(w.text)
        }
        return sb
    }
}
