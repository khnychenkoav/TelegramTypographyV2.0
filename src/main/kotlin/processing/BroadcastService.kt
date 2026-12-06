package com.azarin.typography.processing

import com.github.kotlintelegrambot.Bot
import com.github.kotlintelegrambot.entities.ChatId
import com.github.kotlintelegrambot.entities.Message
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import com.azarin.typography.state.UserRepository
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory

class BroadcastService(
    private val userRepository: UserRepository,
    private val onDelivered: (Long, String) -> Unit,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean()

    override fun close() = scope.cancel()

    fun startBroadcast(messageToBroadcast: Message, bot: Bot) {
        val admin = ChatId.fromId(messageToBroadcast.chat.id)
        if (!active.compareAndSet(false, true)) {
            bot.sendMessage(admin, "Рассылка уже идёт. Дождитесь итогового отчёта.")
            return
        }
        scope.launch {
            val userIds = userRepository.getAllUserIds().filter { it > 0 && it != messageToBroadcast.chat.id }
            if (userIds.isEmpty()) {
                bot.sendMessage(admin, "В базе нет пользователей для рассылки.")
                return@launch
            }
            bot.sendMessage(admin, "Начинаю рассылку для ${userIds.size} пользователей.")
            var delivered = 0
            var blocked = 0
            var failed = 0
            val body = messageToBroadcast.text ?: messageToBroadcast.caption ?: "Вложение из рассылки"
            for (id in userIds) {
                currentCoroutineContext().ensureActive()
                try {
                    when (val code = deliver(bot, messageToBroadcast, id)) {
                        200 -> {
                            delivered++
                            onDelivered(id, "Рассылка\n\n$body")
                        }
                        403 -> {
                            userRepository.removeUser(id)
                            blocked++
                        }
                        else -> {
                            failed++
                            logger.warn("Рассылка: доставка не выполнена, HTTP {}.", code)
                        }
                    }
                    delay(50)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed++
                    logger.warn("Рассылка: локальный сбой доставки или записи результата.")
                }
            }
            bot.sendMessage(admin, "Рассылка завершена.\n\nДоставлено: $delivered\nИсключено после запрета Telegram: $blocked\nДругие ошибки: $failed")
        }.invokeOnCompletion { active.set(false) }
    }

    private suspend fun deliver(bot: Bot, source: Message, id: Long): Int {
        repeat(4) { attempt ->
            val (response, failure) = bot.copyMessage(ChatId.fromId(id), ChatId.fromId(source.chat.id), source.messageId)
            if (failure != null) throw failure
            if (response == null) return 0
            if (response.isSuccessful && response.body()?.ok == true) return 200
            val status = response.code()
            if (status != 429) return status
            val bodyDelay = runCatching {
                val json = Json.parseToJsonElement(response.errorBody()?.use { it.string() }.orEmpty()).jsonObject
                json["parameters"]?.jsonObject?.get("retry_after")?.jsonPrimitive?.longOrNull
            }.getOrNull()
            val seconds = (bodyDelay ?: response.headers()["Retry-After"]?.toLongOrNull() ?: 2L)
                .coerceIn(1, Long.MAX_VALUE / 1_000)
            delay(seconds * 1_000)
            if (attempt == 3) return status
        }
        return 429
    }
}
