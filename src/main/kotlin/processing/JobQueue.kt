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
    val onResult: (String?) -> Unit
)

class JobQueue(private val models: ModelRouter, private val metrics: Metrics) : AutoCloseable {
    private val channel = Channel<LlmJob>(32)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = mutableSetOf<Long>()

    init {
        scope.launch {
            for (job in channel) {
                try {
                    val selected = models.select(job.role)
                    val result = selected?.let { (role, model) ->
                        val started = System.nanoTime()
                        try {
                            model.generateWithHistory(job.systemPrompt, job.history, job.newUserPrompt).also {
                                metrics.add(if (role == ModelRole.FAST) Metric.FAST else Metric.SMART)
                                metrics.add(Metric.AI_TOTAL_MS, (System.nanoTime() - started) / 1_000_000)
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            metrics.add(Metric.AI_ERRORS)
                            null
                        }
                    }
                    if (isActive) runCatching { job.onResult(result) }.onFailure { metrics.add(Metric.DELIVERY_ERRORS) }
                } finally {
                    synchronized(active) {
                        if (active.remove(job.chatId)) metrics.pending.decrementAndGet()
                    }
                }
            }
        }
    }

    fun submit(job: LlmJob): Boolean = synchronized(active) {
        if (job.chatId in active || models.select(job.role) == null) return false
        active.add(job.chatId)
        metrics.pending.incrementAndGet()
        if (channel.trySend(job).isSuccess) return true
        active.remove(job.chatId)
        metrics.pending.decrementAndGet()
        false
    }

    override fun close() {
        synchronized(active) {
            channel.cancel()
            metrics.pending.addAndGet(-active.size.toLong())
            active.clear()
        }
        scope.cancel()
    }
}
