package org.example.processing

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.example.desktop.Metric
import org.example.desktop.Metrics
import org.example.services.ModelRole
import org.example.services.ModelRouter

data class LlmJob(
    val chatId: Long,
    val systemPrompt: String,
    val history: List<Pair<String, String>>,
    val newUserPrompt: String,
    val role: ModelRole = ModelRole.SMART,
    val historyFrom: () -> List<Pair<String, String>> = { history },
    val isCurrent: () -> Boolean = { true },
    val onResult: (String?) -> Unit
)

class JobQueue(
    private val models: ModelRouter,
    private val metrics: Metrics,
    private val onModelFailure: (ModelRole, Exception) -> Unit = { _, _ -> }
) : AutoCloseable {
    private val channel = Channel<LlmJob>(32)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = mutableMapOf<Long, Int>()

    init {
        scope.launch {
            for (job in channel) {
                try {
                    if (!job.isCurrent()) continue
                    val selected = models.select(job.role)
                    val result = selected?.let { (role, model) ->
                        val started = System.nanoTime()
                        try {
                            model.generateWithHistory(job.systemPrompt, job.historyFrom(), job.newUserPrompt).also {
                                metrics.add(if (role == ModelRole.FAST) Metric.FAST else Metric.SMART)
                                metrics.add(Metric.AI_TOTAL_MS, (System.nanoTime() - started) / 1_000_000)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            metrics.add(Metric.AI_ERRORS)
                            onModelFailure(role, error)
                            null
                        }
                    }
                    if (isActive && job.isCurrent()) runCatching { job.onResult(result) }.onFailure { metrics.add(Metric.DELIVERY_ERRORS) }
                } finally {
                    synchronized(active) { finish(job.chatId) }
                }
            }
        }
    }

    fun submit(job: LlmJob): Boolean = synchronized(active) {
        val pending = active[job.chatId] ?: 0
        if (pending >= 3 || models.select(job.role) == null) return false
        active[job.chatId] = pending + 1
        metrics.pending.incrementAndGet()
        if (channel.trySend(job).isSuccess) return true
        finish(job.chatId)
        false
    }

    private fun finish(chatId: Long) {
        val remaining = active[chatId] ?: return
        if (remaining == 1) active.remove(chatId) else active[chatId] = remaining - 1
        metrics.pending.decrementAndGet()
    }

    override fun close() {
        synchronized(active) {
            channel.cancel()
            metrics.pending.addAndGet(-active.values.sum().toLong())
            active.clear()
        }
        scope.cancel()
    }
}
