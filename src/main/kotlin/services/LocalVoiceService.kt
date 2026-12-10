package com.azarin.typography.services

import com.azarin.typography.desktop.VoiceModelPreset
import com.azarin.typography.desktop.VoiceSettings
import io.github.jaredmdobson.concentus.OpusDecoder
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Local voice transcription powered by whisper.cpp:
 * - Pure-JVM Ogg/Opus -> 16 kHz mono PCM WAV decoding (no ffmpeg needed for Telegram voice).
 * - Local whisper-cli.exe execution with on-demand model download (Tiny / Base / Small Q5).
 */
internal class LocalVoiceService(private val dataDirectory: Path) {
    private val voiceDir: Path = dataDirectory.resolve("local-voice")
    private val binDir: Path = voiceDir.resolve("bin")
    private val modelsDir: Path = voiceDir.resolve("models")
    private val http = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    fun binaryPath(): Path = binDir.resolve("whisper-cli.exe")
    fun modelPath(preset: VoiceModelPreset): Path = modelsDir.resolve(preset.fileName)

    fun isInstalled(preset: VoiceModelPreset): Boolean =
        Files.isRegularFile(binaryPath()) && Files.isRegularFile(modelPath(preset)) && Files.size(modelPath(preset)) > 1_000_000L

    fun statusSummary(settings: VoiceSettings): String = when {
        !settings.enabled -> "Распознавание голоса выключено."
        !Files.isRegularFile(binaryPath()) -> "Движок whisper.cpp не установлен. Нажмите «Установить движок и модель»."
        !Files.isRegularFile(modelPath(settings.model)) -> "Модель ${settings.model.fileName} не скачана. Нажмите «Установить движок и модель»."
        else -> "Готово к работе локально (${settings.model.title})."
    }

    fun install(preset: VoiceModelPreset, onProgress: (String) -> Unit) {
        Files.createDirectories(binDir)
        Files.createDirectories(modelsDir)

        if (!Files.isRegularFile(binaryPath())) {
            onProgress("Ищу актуальную сборку whisper.cpp для Windows…")
            val zipUrl = resolveWhisperZipUrl()
            onProgress("Скачиваю whisper.cpp для Windows…")
            val zipPath = voiceDir.resolve("whisper-bin-x64.zip")
            downloadFile(zipUrl, zipPath, onProgress, "whisper.cpp")
            onProgress("Распаковываю whisper-cli.exe…")
            ZipInputStream(Files.newInputStream(zipPath)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = Path.of(entry.name).fileName.toString()
                        if (name.endsWith(".exe", true) || name.endsWith(".dll", true)) {
                            Files.copy(zis, binDir.resolve(name), StandardCopyOption.REPLACE_EXISTING)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            runCatching { Files.deleteIfExists(zipPath) }
            require(Files.isRegularFile(binaryPath())) { "В архиве whisper.cpp не найден whisper-cli.exe." }
        }

        val targetModel = modelPath(preset)
        if (!Files.isRegularFile(targetModel) || Files.size(targetModel) < 1_000_000L) {
            onProgress("Скачиваю модель ${preset.fileName} (${preset.sizeHint})…")
            val tmp = modelsDir.resolve("${preset.fileName}.part")
            downloadFile(preset.downloadUrl, tmp, onProgress, preset.fileName)
            Files.move(tmp, targetModel, StandardCopyOption.REPLACE_EXISTING)
        }
        onProgress("Готово: локальное распознавание речи установлено.")
    }

    private fun resolveWhisperZipUrl(): String = runCatching {
        val req = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/ggml-org/whisper.cpp/releases?per_page=10"))
            .timeout(Duration.ofSeconds(12))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "TypographyBot")
            .GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        if (resp.statusCode() !in 200..299) return WHISPER_WIN_ZIP
        Regex("\"(https://github\\.com/ggml-org/whisper\\.cpp/releases/download/[^\"]+/whisper-bin-x64\\.zip)\"")
            .find(resp.body())?.groupValues?.get(1) ?: WHISPER_WIN_ZIP
    }.getOrDefault(WHISPER_WIN_ZIP)

    private fun downloadFile(url: String, destination: Path, onProgress: (String) -> Unit, label: String) {
        val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(15)).GET().build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream())
        require(resp.statusCode() in 200..299) { "Не удалось скачать $label (HTTP ${resp.statusCode()})." }
        val total = resp.headers().firstValueAsLong("Content-Length").orElse(-1L)
        var readTotal = 0L
        var lastPct = -1
        resp.body().use { input ->
            Files.newOutputStream(destination).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    readTotal += n
                    if (total > 0) {
                        val pct = ((readTotal * 100) / total).toInt().coerceIn(0, 100)
                        if (pct >= lastPct + 5) {
                            lastPct = pct
                            onProgress("Скачиваю $label: $pct% (${readTotal / 1_048_576} / ${total / 1_048_576} МБ)")
                        }
                    }
                }
            }
        }
    }

    fun transcribe(audioBytes: ByteArray, fileName: String, settings: VoiceSettings): String? {
        if (!settings.enabled || !isInstalled(settings.model)) return null
        val wavFile = Files.createTempFile("voice-", ".wav")
        val outPrefix = Files.createTempFile("voice-out-", "")
        val txtFile = Path.of("${outPrefix.toAbsolutePath()}.txt")
        try {
            val wavBytes = when {
                isWav(audioBytes) -> audioBytes
                isOgg(audioBytes) -> oggOpusToWav48k(audioBytes)
                else -> convertViaFfmpeg(audioBytes, fileName) ?: return null
            }
            if (wavBytes.size <= 1600) return null
            Files.write(wavFile, wavBytes)

            val cmd = listOf(
                binaryPath().toAbsolutePath().toString(),
                "-m", modelPath(settings.model).toAbsolutePath().toString(),
                "-l", settings.language.ifBlank { "ru" },
                "-nt",
                "--no-prints",
                "-otxt",
                "-of", outPrefix.toAbsolutePath().toString(),
                "-f", wavFile.toAbsolutePath().toString()
            )
            val proc = ProcessBuilder(cmd).directory(binDir.toFile()).redirectErrorStream(true).start()
            val stdout = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            if (!proc.waitFor(90, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return null
            }
            val raw = if (Files.isRegularFile(txtFile)) {
                Files.readString(txtFile, Charsets.UTF_8)
            } else {
                stdout.lines().filterNot { it.startsWith("read_audio_data:") || it.startsWith("output_txt:") }.joinToString("\n")
            }
            val cleaned = raw.lines()
                .map(String::trim)
                .filter { it.isNotBlank() && !it.startsWith("[") }
                .joinToString(" ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.isBlank() || isWhisperHallucination(cleaned)) return null
            return cleaned
        } finally {
            runCatching { Files.deleteIfExists(wavFile) }
            runCatching { Files.deleteIfExists(outPrefix) }
            runCatching { Files.deleteIfExists(txtFile) }
        }
    }

    private fun convertViaFfmpeg(bytes: ByteArray, fileName: String): ByteArray? {
        val ext = fileName.substringAfterLast('.', "bin").take(8)
        val src = Files.createTempFile("voice-src-", ".$ext")
        val dst = Files.createTempFile("voice-dst-", ".wav")
        return try {
            Files.write(src, bytes)
            val p = ProcessBuilder("ffmpeg", "-y", "-i", src.toString(), "-ar", "16000", "-ac", "1", "-f", "wav", dst.toString())
                .redirectErrorStream(true).start()
            if (p.waitFor(20, TimeUnit.SECONDS) && p.exitValue() == 0 && Files.isRegularFile(dst)) Files.readAllBytes(dst) else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { Files.deleteIfExists(src) }
            runCatching { Files.deleteIfExists(dst) }
        }
    }

    companion object {
        const val WHISPER_WIN_ZIP = "https://github.com/ggml-org/whisper.cpp/releases/download/b5907/whisper-bin-x64.zip"

        private fun isWav(b: ByteArray): Boolean = b.size >= 12 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()

        private fun isOgg(b: ByteArray): Boolean = b.size >= 4 &&
            b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() && b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()

        /** Decodes Ogg/Opus packets at native 48 kHz mono PCM WAV (whisper-cli resamples cleanly via miniaudio). */
        internal fun oggOpusToWav48k(ogg: ByteArray): ByteArray {
            val packets = extractOggPackets(ogg)
            val decoder = OpusDecoder(48000, 1)
            val pcmOut = ByteArrayOutputStream()
            val frameBuf = ShortArray(5760)
            var peak = 0
            for (pkt in packets) {
                if (pkt.size >= 8 && (startsWithAscii(pkt, "OpusHead") || startsWithAscii(pkt, "OpusTags"))) continue
                if (pkt.isEmpty()) continue
                val samples = runCatching { decoder.decode(pkt, 0, pkt.size, frameBuf, 0, frameBuf.size, false) }.getOrDefault(0)
                if (samples > 0) {
                    val bb = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until samples) {
                        val s = frameBuf[i]
                        val a = kotlin.math.abs(s.toInt())
                        if (a > peak) peak = a
                        bb.putShort(s)
                    }
                    pcmOut.write(bb.array())
                }
            }
            if (peak < 100) return ByteArray(0)
            return wrapPcmAsWav(pcmOut.toByteArray(), 48000, 1)
        }

        private fun isWhisperHallucination(text: String): Boolean {
            val lower = text.lowercase()
            return listOf("редактор субтитров", "корректор", "субтитры сделал", "субтитры подогнал", "продолжение следует")
                .any { it in lower }
        }

        private fun extractOggPackets(data: ByteArray): List<ByteArray> {
            val packets = mutableListOf<ByteArray>()
            var pos = 0
            var current = ByteArrayOutputStream()
            while (pos + 27 <= data.size) {
                if (data[pos] != 'O'.code.toByte() || data[pos + 1] != 'g'.code.toByte() ||
                    data[pos + 2] != 'g'.code.toByte() || data[pos + 3] != 'S'.code.toByte()) {
                    pos++
                    continue
                }
                val segCount = data[pos + 26].toInt() and 0xFF
                val segTableStart = pos + 27
                var bodyPos = segTableStart + segCount
                if (bodyPos > data.size) break
                for (i in 0 until segCount) {
                    val segLen = data[segTableStart + i].toInt() and 0xFF
                    if (bodyPos + segLen > data.size) break
                    current.write(data, bodyPos, segLen)
                    bodyPos += segLen
                    if (segLen < 255) {
                        packets += current.toByteArray()
                        current = ByteArrayOutputStream()
                    }
                }
                pos = bodyPos
            }
            if (current.size() > 0) packets += current.toByteArray()
            return packets
        }

        private fun startsWithAscii(bytes: ByteArray, prefix: String): Boolean {
            if (bytes.size < prefix.length) return false
            for (i in prefix.indices) if (bytes[i] != prefix[i].code.toByte()) return false
            return true
        }

        internal fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int, channels: Int): ByteArray {
            val byteRate = sampleRate * channels * 2
            val out = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt(36 + pcm.size)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16)
            out.putShort(1) // PCM
            out.putShort(channels.toShort())
            out.putInt(sampleRate)
            out.putInt(byteRate)
            out.putShort((channels * 2).toShort())
            out.putShort(16)
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(pcm.size)
            out.put(pcm)
            return out.array()
        }
    }
}
