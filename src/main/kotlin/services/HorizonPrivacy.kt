package com.azarin.typography.services

import ai.djl.huggingface.tokenizers.jni.LibUtils
import ai.djl.huggingface.tokenizers.jni.TokenizersLibrary
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

/**
 * Local CPU-only inference for the pinned Horizon PII Redactor model. No text is sent via an API.
 * A null result means the layer could not reliably inspect the whole input, not that it was clean.
 */
internal class HorizonPrivacy(directory: Path) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }
    private val native = TokenizersLibrary.LIB
    private val labels: List<String>
    private var tokenizer: Long = 0
    private val session: OrtSession

    init {
        val config = Json.parseToJsonElement(Files.readString(directory.resolve("config.json"))).jsonObject
        val labelConfig = config.getValue("id2label").jsonObject
        labels = (0 until labelConfig.size).map {
            requireNotNull(labelConfig.getValue(it.toString()).jsonPrimitive.contentOrNull)
        }
        require(labels.size == 59 && labels.firstOrNull() == "O" &&
            labels.drop(1).all { it.matches(Regex("[BI]-[A-Z_]+")) })
        // Direct JNI loading of a local tokenizer JSON skips DJL's high-level telemetry path.
        // Never allow DJL's optional CUDA JNI download path from this privacy component.
        require(System.getenv("RUST_FLAVOR").isNullOrEmpty() || System.getenv("RUST_FLAVOR") == "cpu")
        System.setProperty("RUST_FLAVOR", "cpu")
        System.setProperty("ai.djl.offline", "true")
        System.setProperty("OPT_OUT_TRACKING", "true")
        LibUtils.checkStatus()
        tokenizer = native.createTokenizerFromString(Files.readString(directory.resolve("tokenizer.json")))
        require(tokenizer != 0L)
        try {
            native.disableTruncation(tokenizer)
            native.disablePadding(tokenizer)
            session = OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                options.setInterOpNumThreads(1)
                env.createSession(directory.resolve("model_quantized.onnx").toAbsolutePath().toString(), options)
            }
        } catch (failure: Throwable) {
            native.deleteTokenizer(tokenizer)
            tokenizer = 0
            throw failure
        }
        if (session.inputNames != setOf("input_ids", "attention_mask") || session.outputNames != setOf("logits")) {
            close()
            error("Неожиданная схема модели распознавания персональных данных.")
        }
    }

    /** Delete detected spans. Keeping source punctuation and whitespace is harmless to the later closed projection. */
    @Synchronized
    fun redact(text: String): String? = inspect(text)?.let { spans ->
        if (spans.isEmpty()) return@let text
        buildString(text.length) {
            var next = 0
            for ((start, end) in spans) {
                append(text, next, start)
                append(' ')
                next = end
            }
            append(text, next, text.length)
        }
    }

    @Synchronized
    fun hasPrivateSpans(text: String): Boolean? = inspect(text)?.isNotEmpty()

    private fun inspect(text: String): List<Pair<Int, Int>>? {
        if (tokenizer == 0L || text.length > 2400 || !validUnicode(text)) return null
        if (text.isBlank()) return emptyList()
        return try {
            val encoded = native.encode(tokenizer, text, true)
            if (encoded == 0L) return null
            try {
                val ids = native.getTokenIds(encoded)
                val mask = native.getAttentionMask(encoded)
                val specials = native.getSpecialTokenMask(encoded)
                val tokenSpans = native.getTokenCharSpans(encoded)
                if (ids.size !in 3..1024 || mask.size != ids.size || tokenSpans.size != ids.size ||
                    specials.size != ids.size || mask.any { it != 1L }) return null
                val offsets = utf16Offsets(text)
                val covered = BooleanArray(offsets.size - 1)
                val spans = ArrayList<Pair<Int, Int>>(ids.size)
                for (i in ids.indices) {
                    if (specials[i] !in 0L..1L) return null
                    if (specials[i] == 1L) {
                        spans += 0 to 0
                        continue
                    }
                    val tokenSpan = tokenSpans[i] ?: return null
                    val start = tokenSpan.start
                    val end = tokenSpan.end
                    if (start !in 0 until end || end >= offsets.size) return null
                    for (j in start until end) covered[j] = true
                    spans += offsets[start] to offsets[end]
                }
                // Refuse to call text clean if normalization silently dropped a substantive character.
                if (covered.indices.any { !covered[it] && !Character.isWhitespace(text.codePointAt(offsets[it])) }) return null
                OnnxTensor.createTensor(env, arrayOf(ids)).use { input ->
                    OnnxTensor.createTensor(env, arrayOf(mask)).use { attention ->
                        session.run(mapOf("input_ids" to input, "attention_mask" to attention)).use { out ->
                            val rows = out.get("logits").orElse(null)?.value as? Array<*> ?: return null
                            val tokens = rows.singleOrNull() as? Array<*> ?: return null
                            if (tokens.size != ids.size) return null
                            val sensitive = ArrayList<Pair<Int, Int>>()
                            for (i in tokens.indices) {
                                if (specials[i] == 1L) continue
                                val scores = tokens[i] as? FloatArray ?: return null
                                if (scores.size != labels.size || scores.any { !it.isFinite() }) return null
                                val best = scores.indices.maxByOrNull { scores[it] } ?: return null
                                if (best != 0) sensitive += spans[i]
                            }
                            redactRanges(text, sensitive)
                        }
                    }
                }
            } finally {
                native.deleteEncoding(encoded)
            }
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    @Synchronized
    override fun close() {
        if (tokenizer == 0L) return
        val handle = tokenizer
        tokenizer = 0
        try {
            native.deleteTokenizer(handle)
        } finally {
            session.close()
        }
    }

    companion object {
        internal fun utf16Offsets(text: String): IntArray {
            val out = IntArray(text.codePointCount(0, text.length) + 1)
            for (i in 0 until out.lastIndex) {
                out[i + 1] = out[i] + Character.charCount(text.codePointAt(out[i]))
            }
            return out
        }

        private fun validUnicode(text: String): Boolean =
            text.codePoints().noneMatch { it in 0xD800..0xDFFF || it == 0 }

        /**
         * A model can flag only one subword of a surname or account.
         * Expand over adjacent words/account punctuation, but do not bleed into other words across whitespace.
         */
        internal fun redactRanges(text: String, spans: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
            fun withinWord(cp: Int): Boolean = Character.isLetterOrDigit(cp) ||
                Character.getType(cp) in setOf(6, 7, 8) || cp in intArrayOf(
                    '.'.code, '_'.code, '-'.code, '@'.code, '+'.code, '/'.code,
                )
            val sorted = spans.map { (start, end) ->
                var a = start
                var b = end
                // SentencePiece spans may include the space before a word.
                while (a < b && Character.isWhitespace(text.codePointAt(a))) a += Character.charCount(text.codePointAt(a))
                while (a > 0 && withinWord(text.codePointBefore(a))) a -= Character.charCount(text.codePointBefore(a))
                while (b < text.length && withinWord(text.codePointAt(b))) b += Character.charCount(text.codePointAt(b))
                a to b
            }.sortedBy { it.first }
            val merged = ArrayList<Pair<Int, Int>>()
            for ((a, b) in sorted) {
                val prior = merged.lastOrNull()
                if (prior != null && a <= prior.second) merged[merged.lastIndex] = prior.first to maxOf(prior.second, b)
                else merged += a to b
            }
            return merged
        }
    }
}
