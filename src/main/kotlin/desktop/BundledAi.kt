package com.azarin.typography.desktop

import kotlinx.serialization.json.*
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

internal const val BUNDLED_CONTEXT_TOKENS = 12_288

/** llama.cpp keeps all experts of the first N MoE layers in RAM; the rest of the model uses the GPU. */
internal const val BUNDLED_CPU_MOE_LAYERS = 48

internal enum class LocalAiProfile(val title: String, val weights: String, val layers: Int, val cpuFallback: Boolean,
                                   val cpuMoe: Int = 0) {
    CPU("Ноутбук: Qwen3 1.7B · CPU", "Qwen3-1.7B-Q4_K_M.gguf", 0, true),
    COMPACT("Быстрая локальная: Qwen3 0.6B · CPU", "Qwen3-0.6B-Q4_0.gguf", 0, true),
    CUDA("NVIDIA: Qwen3 1.7B · CUDA (при сбое — CPU)", "Qwen3-1.7B-Q4_K_M.gguf", 99, true),
    BALANCED("NVIDIA: Qwen3 4B · дополнительные веса", "Qwen3-4B-Q4_K_M.gguf", 32, false),
    MOE("NVIDIA: Qwen3 30B-A3B · эксперты в ОЗУ", "Qwen3-30B-A3B-Q4_K_M.gguf", 99, false, BUNDLED_CPU_MOE_LAYERS);

    override fun toString() = title
    fun settings() = ModelSettings(provider = Provider.BUNDLED, model = name)
}

internal fun isLocalModelAddress(value: String): Boolean = runCatching {
    val parsed = URI.create(value)
    parsed.scheme in setOf("http", "https") &&
        parsed.host in setOf("127.0.0.1", "[::1]", "localhost") &&
        parsed.userInfo == null && parsed.query == null && parsed.fragment == null
}.getOrDefault(false)

internal fun clientModel(settings: ModelSettings): ModelSettings = when {
    settings.provider in setOf(Provider.OFF, Provider.BUNDLED) -> settings
    settings.provider in setOf(Provider.OLLAMA, Provider.LLAMA_CPP, Provider.COMPATIBLE) &&
        isLocalModelAddress(settings.url) -> settings
    else -> ModelSettings()
}

internal object LocalAiNoProxy : ProxySelector() {
    override fun select(uri: URI): List<Proxy> = listOf(Proxy.NO_PROXY)
    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
}

internal class BundledAi private constructor(private val process: Process, val settings: ModelSettings) : AutoCloseable {
    private val shutdown = Thread { terminateProcess(process) }
    init {
        liveProcesses += this
        Runtime.getRuntime().addShutdownHook(shutdown)
    }
    override fun close() {
        liveProcesses -= this
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdown) }
        terminateProcess(process)
    }

    companion object {
        private val liveProcesses = java.util.concurrent.ConcurrentHashMap.newKeySet<BundledAi>()
        @Volatile private var addonCuda: Path? = null

        private fun terminateProcess(process: Process) {
            runCatching {
                process.descendants().forEach { runCatching { it.destroyForcibly() } }
                process.destroy()
                if (!process.waitFor(400, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(400, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
        }

        /** Force-stops every bundled llama-server process started by this JVM. */
        fun stopAll() {
            liveProcesses.toList().forEach { runCatching { it.close() } }
            liveProcesses.clear()
        }

        /** Points model launches at the optional CUDA add-on installed from the panel. */
        fun configure(dataDirectory: Path) {
            addonCuda = dataDirectory.resolve("local-ai-cuda")
        }

        private fun home(): Path? = runCatching {
            Path.of(BundledAi::class.java.protectionDomain.codeSource.location.toURI())
                .takeIf(Files::isRegularFile)?.parent?.resolve("local-ai")
        }.getOrNull()

        private fun cudaDirectory(root: Path): Path? {
            addonCuda?.let { if (Files.isRegularFile(it.resolve("llama-server.exe"))) return it }
            return root.resolve("cuda").takeIf { Files.isRegularFile(it.resolve("llama-server.exe")) }
        }

        fun cudaInstalled(): Boolean = runCatching {
            addonCuda?.let { Files.isRegularFile(it.resolve("llama-server.exe")) } == true ||
                home()?.let { cudaDirectory(it) != null } == true
        }.getOrDefault(false)

        fun installed(): Boolean = home()?.let { root ->
            Files.isRegularFile(root.resolve("cpu/llama-server.exe")) &&
                Files.isRegularFile(root.resolve("models/${LocalAiProfile.CPU.weights}"))
        } == true

        fun open(config: ModelSettings, notice: (String) -> Unit = {}): BundledAi = open(config, null, notice)

        fun open(config: ModelSettings, library: LocalModelLibrary?, notice: (String) -> Unit = {}): BundledAi {
            val profile = LocalAiProfile.entries.firstOrNull { it.name == config.model }
            val root = home() ?: throw OperationMessage("В этой сборке нет встроенного llama.cpp.")
            if (profile == null) {
                val entry = library?.resolve(config.model)
                    ?: throw OperationMessage("Выбранная модель не найдена в списке локальных моделей.")
                LocalModelLibrary.verifyGguf(entry.path)
                return launch(root, entry.path, null, config, if (entry.cuda) 99 else 0,
                    if (entry.cuda && entry.moe) BUNDLED_CPU_MOE_LAYERS else 0)
            }
            val weights = root.resolve("models/${profile.weights}")
            if (!Files.isRegularFile(weights)) throw OperationMessage("В сборке нет файла модели ${profile.weights}.")
            try {
                return launch(root, weights, profile, config, profile.layers, profile.cpuMoe)
            } catch (error: Exception) {
                if (error is InterruptedException || !profile.cpuFallback || profile.layers == 0) throw error
                notice("CUDA недоступна, пробую встроенную CPU-модель.")
                return launch(root, weights, profile, config, 0)
            }
        }

        fun openPrivacyDecision(weights: Path): BundledAi {
            val root = home() ?: throw OperationMessage("В этой сборке нет встроенного llama.cpp.")
            if (!Files.isRegularFile(weights)) throw OperationMessage("Пакет моделей защиты не установлен.")
            return launch(root, weights, null, ModelSettings(), 0, privacyDecision = true)
        }

        private fun launch(root: Path, weights: Path, profile: LocalAiProfile?, config: ModelSettings, layers: Int,
                           cpuMoe: Int = 0, privacyDecision: Boolean = false): BundledAi {
            val cuda = layers > 0
            val engineDir = if (cuda) cudaDirectory(root)
                ?: throw OperationMessage("Дополнение CUDA не установлено. Откройте «Модели → Локальная библиотека» и установите CUDA-дополнение из ZIP.")
            else root.resolve("cpu")
            val exe = engineDir.resolve("llama-server.exe")
            if (!Files.isRegularFile(exe)) throw OperationMessage("В этой сборке нет выбранного движка llama.cpp.")
            fun start(offload: Int): BundledAi {
                val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                val key = UUID.randomUUID().toString()
                val alias = if (privacyDecision) "azarin-privacy-decision" else "azarin-${profile?.name?.lowercase() ?: "custom"}"
                val flags = mutableListOf(exe.toString(), "--model", weights.toString(), "--host", "127.0.0.1",
                    "--port", port.toString(), "--alias", alias, "--api-key", key, "--ctx-size",
                    if (privacyDecision) "4096" else BUNDLED_CONTEXT_TOKENS.toString(),
                    "--threads", "4", "--parallel", "1", "--n-gpu-layers", layers.toString(), "--no-webui")
                if (cuda && offload > 0) flags += listOf("--n-cpu-moe", offload.toString())
                if (privacyDecision) flags += listOf("--batch-size", "4096", "--ubatch-size", "4096",
                    "--no-cache-prompt", "--no-context-shift")
                val process = ProcessBuilder(flags)
                    .directory(exe.parent.toFile()).redirectInput(ProcessBuilder.Redirect.PIPE)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val local = BundledAi(process, ModelSettings(Provider.LLAMA_CPP, "http://127.0.0.1:$port/v1", alias,
                    key, timeoutSeconds = if (config.timeoutSeconds == 0) 120 else config.timeoutSeconds, builtIn = true))
                try {
                    val verifier = HttpClient.newBuilder().proxy(LocalAiNoProxy).connectTimeout(Duration.ofSeconds(2)).build()
                    val request = HttpRequest.newBuilder(URI.create("${local.settings.url}/models"))
                        .timeout(Duration.ofSeconds(2)).header("Authorization", "Bearer $key").GET().build()
                    val deadline = System.nanoTime() + Duration.ofSeconds(if (profile == null || profile == LocalAiProfile.MOE) 180 else 45).toNanos()
                    while (process.isAlive && System.nanoTime() < deadline) {
                        val response = try {
                            verifier.send(request, HttpResponse.BodyHandlers.ofString())
                        } catch (_: java.io.IOException) {
                            null
                        }
                        val found = if (response?.statusCode() == 200) runCatching {
                            Json.parseToJsonElement(response.body()).jsonObject["data"]?.jsonArray
                                ?.any { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == alias } == true
                        }.getOrDefault(false) else false
                        if (found && process.isAlive) return local
                        Thread.sleep(250)
                    }
                    throw OperationMessage("Локальная модель не запустилась. Проверьте комплект, драйвер и свободную память.")
                } catch (error: Exception) {
                    local.close()
                    throw error
                }
            }
            return try {
                start(cpuMoe)
            } catch (error: Exception) {
                if (error is InterruptedException || cpuMoe <= 0) throw error
                // Older CUDA builds do not know --n-cpu-moe. Keep the model usable without the offload.
                start(0)
            }
        }
    }
}
