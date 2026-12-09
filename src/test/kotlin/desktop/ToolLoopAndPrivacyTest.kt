package com.azarin.typography.desktop

import com.azarin.typography.bot.consultationTools
import com.azarin.typography.processing.JobQueue
import com.azarin.typography.processing.LlmJob
import com.azarin.typography.processing.ToolExecution
import com.azarin.typography.services.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class ToolLoopAndPrivacyTest {
    @Test
    fun canonicalOpenAiPayloadGroupsParallelCallsIntoSingleAssistantMessage() {
        val c1 = ToolCall("call_a", "calculate_price", buildJsonObject { put("x", 1) })
        val c2 = ToolCall("call_b", "get_cart", buildJsonObject {})
        val ex = listOf(ToolExchange(c1, """{"ok":1}""", round = 0), ToolExchange(c2, """{"ok":2}""", round = 0))
        val payload = NativeToolsCodec.buildToolPayload(
            "gpt-5.6-sol", isGiga = false, isOpenAiOSeries = false, isReasoning = false,
            maxTokens = 800, temperature = 0.3, messages = listOf("user" to "hi"),
            tools = consultationTools(false), exchanges = ex
        )
        val msgs = payload["messages"]!!.jsonArray
        // user + 1 assistant (2 tool_calls) + 2 tool responses = 4 messages total
        assertEquals(4, msgs.size)
        val assistant = msgs[1].jsonObject
        assertEquals("assistant", assistant["role"]?.jsonPrimitive?.content)
        assertEquals(2, assistant["tool_calls"]!!.jsonArray.size)
        assertEquals("tool", msgs[2].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("call_a", msgs[2].jsonObject["tool_call_id"]?.jsonPrimitive?.content)
        assertEquals("tool", msgs[3].jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("call_b", msgs[3].jsonObject["tool_call_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun parseToolCallsReportsMalformedJsonInsteadOfSilentEmptyObject() {
        val msg = Json.parseToJsonElement(
            """{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"update_cart","arguments":"{broken"}}]}"""
        ).jsonObject
        val parsed = NativeToolsCodec.parseToolCalls(msg)
        assertEquals(1, parsed.size)
        assertNotNull(parsed.single().parseError)
    }

    @Test
    fun jobQueueRunsMultiRoundToolsWithEscalationDedupMalformedGuardAndMetrics() {
        val fastHits = AtomicInteger()
        val smartHits = AtomicInteger()
        val execHits = AtomicInteger()
        val observedExchanges = mutableListOf<List<ToolExchange>>()

        val fast = object : LlmService, ToolCapableLlm {
            override val supportsNativeTools = true
            override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, onUsage: (TokenUsage) -> Unit) = ""
            override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null
            override suspend fun generateWithTools(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, tools: List<ToolSpec>, exchanges: List<ToolExchange>, onUsage: (TokenUsage) -> Unit): ToolStep {
                fastHits.incrementAndGet()
                return ToolStep.Calls(listOf(
                    ToolCall("c1", "calculate_price", buildJsonObject { put("q", 100) }),
                    ToolCall("c2", "update_cart", buildJsonObject {}, parseError = "bad json")
                ))
            }
        }
        val smart = object : LlmService, ToolCapableLlm {
            override val supportsNativeTools = true
            override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, onUsage: (TokenUsage) -> Unit) = ""
            override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null
            override suspend fun generateWithTools(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, tools: List<ToolSpec>, exchanges: List<ToolExchange>, onUsage: (TokenUsage) -> Unit): ToolStep {
                observedExchanges += exchanges
                return when (smartHits.incrementAndGet()) {
                    1 -> ToolStep.Calls(listOf(ToolCall("c3", "calculate_price", buildJsonObject { put("q", 100) }))) // exact duplicate!
                    else -> ToolStep.Final("Итого: 1000 ₽.")
                }
            }
        }
        val tmp = Files.createTempDirectory("tool-loop-test")
        val metrics = Metrics(tmp.resolve("metrics.json"))
        val router = ModelRouter(ModelSettings(), ModelSettings(), fastOverride = fast, smartOverride = smart)
        val queue = JobQueue(router, metrics)
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>()
        try {
            queue.submit(LlmJob(
                chatId = 42L, systemPrompt = "sys", history = emptyList(), newUserPrompt = "цена?",
                role = ModelRole.FAST, nativeTools = consultationTools(false),
                executeTool = { call ->
                    execHits.incrementAndGet()
                    ToolExecution("""{"total":"1000"}""", escalateToSmart = call.name == "calculate_price")
                }
            ) { res -> out.set(res); latch.countDown() })
            assertTrue(latch.await(5, TimeUnit.SECONDS))
        } finally {
            queue.close()
        }

        assertEquals("Итого: 1000 ₽.", out.get())
        assertEquals(1, fastHits.get())
        assertEquals(2, smartHits.get(), "Expected escalation from FAST to SMART")
        assertEquals(1, execHits.get(), "Duplicate tool call should be deduplicated and malformed call skipped")
        assertEquals(3L, metrics[Metric.TOOL_CALLS])
        assertEquals(1L, metrics[Metric.TOOL_ERRORS])
        assertTrue(observedExchanges.last().last().resultJson.contains("\"cached\":true"))
    }

    @Test
    fun maskedCloudTextRedactsPersonalDataInsideToolExchanges() {
        var sentExchanges: List<ToolExchange> = emptyList()
        val fakeCloud = object : LlmService, ToolCapableLlm {
            override val supportsNativeTools = true
            override suspend fun generateWithHistory(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, onUsage: (TokenUsage) -> Unit) = "ok"
            override suspend fun generateImage(prompt: String, onUsage: (TokenUsage) -> Unit): ByteArray? = null
            override suspend fun generateWithTools(systemPrompt: String, history: List<Pair<String, String>>, newUserPrompt: String, tools: List<ToolSpec>, exchanges: List<ToolExchange>, onUsage: (TokenUsage) -> Unit): ToolStep {
                sentExchanges = exchanges
                return ToolStep.Final("ok")
            }
        }
        val masked = MaskedCloudText(fakeCloud, fallback = null, enabled = true)
        val leaky = ToolExchange(
            ToolCall("c1", "update_cart", buildJsonObject { put("product", "Визитки Иван +7 999 123-45-67") }),
            """{"cart":"Визитки Иван +7 999 123-45-67"}"""
        )
        runBlocking {
            masked.generateWithTools("sys", emptyList(), "покажи корзину", consultationTools(false), listOf(leaky),
                allowCloud = true, knownPrivate = listOf("Иван"), onUsage = {})
        }
        assertEquals(1, sentExchanges.size)
        assertFalse("123-45-67" in sentExchanges.single().resultJson)
        assertFalse("123-45-67" in sentExchanges.single().call.arguments.toString())
        assertFalse("Иван" in sentExchanges.single().resultJson)
    }

    @Test
    fun chatPdfExporterRendersValidMultiPageRussianPdf() {
        val now = System.currentTimeMillis()
        val msgs = (1..35).map { i ->
            ChatMessage(
                utc = now + i * 60_000L,
                author = when (i % 3) { 0 -> ChatAuthor.OPERATOR; 1 -> ChatAuthor.CLIENT; else -> ChatAuthor.BOT },
                text = "Сообщение #$i: Нужны картонные коробки с брендированием «СвечиВсем», 300 шт. под 5 свечей и 100 шт. под 10 свечей. Чёрный матовый картон.",
                managerName = if (i % 3 == 0) "Артём" else null
            )
        }
        val pdf = com.azarin.typography.bot.ChatPdfExporter.render("Диалог · AZ-000010 · Артём", "Сообщений: ${msgs.size}", msgs)
        val ascii = String(pdf, Charsets.ISO_8859_1)
        assertTrue(ascii.startsWith("%PDF-1.4"))
        assertTrue(ascii.trimEnd().endsWith("%%EOF"))
        assertTrue("/Count 2" in ascii || "/Count 3" in ascii || "/Count 4" in ascii, "Expected multi-page PDF")
        val preflight = com.azarin.typography.bot.PreflightChecker.inspect("dialog-AZ-000010.pdf", pdf, null)
        assertNotNull(preflight)
        assertContains(preflight.summary, "210×297 мм")
    }
}
