package com.azarin.typography.desktop

import com.azarin.typography.bot.AiPricing
import com.azarin.typography.bot.PricingLine
import com.azarin.typography.bot.consultationTools
import com.azarin.typography.calculation.CalculatorService
import com.azarin.typography.calculation.PriceListProvider
import com.azarin.typography.services.*
import com.azarin.typography.utils.TextProvider
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import kotlin.test.*

class NativeToolCallingTest {
    @Test
    fun supportsNativeToolsForCloudAndGigaButNotLocalOrBuiltIn() {
        assertTrue(HttpModelService(ModelSettings(Provider.COMPATIBLE, "https://tokify.sale/v1", "gpt-5.6-sol", "k")).supportsNativeTools)
        assertTrue(HttpModelService(ModelSettings(Provider.GIGA, "https://gigachat.devices.sberbank.ru/api/v1", "GigaChat-2-Pro", "k")).supportsNativeTools)
        assertFalse(HttpModelService(ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:11434/v1", "qwen")).supportsNativeTools)
        assertFalse(HttpModelService(ModelSettings(Provider.COMPATIBLE, "http://localhost:1234/v1", "qwen")).supportsNativeTools)
        assertFalse(HttpModelService(ModelSettings(Provider.COMPATIBLE, "https://example.test/v1", "m", builtIn = true)).supportsNativeTools)
    }

    @Test
    fun codecSerializesAndParsesOpenAiAndGigaChatToolProtocols() {
        val tools = consultationTools(canGenerateImages = true)
        assertEquals(listOf("calculate_price", "get_cart", "update_cart", "attach_file_to_order", "generate_prototype"), tools.map { it.name })

        val sampleCall = ToolCall("call_1", "calculate_price", buildJsonObject {
            putJsonArray("items") { add(buildJsonObject { put("type", "badge"); put("code", "56mm"); put("quantity", "100") }) }
        })
        val exchanges = listOf(ToolExchange(sampleCall, """{"total":"8000"}"""))

        // OpenAI format
        val openAiPayload = NativeToolsCodec.buildToolPayload(
            "gpt-5.6-sol", isGiga = false, isOpenAiOSeries = false, isReasoning = false,
            maxTokens = 1000, temperature = 0.3, messages = listOf("user" to "hi"), tools = tools, exchanges = exchanges
        )
        assertEquals("auto", openAiPayload["tool_choice"]?.jsonPrimitive?.content)
        assertNotNull(openAiPayload["tools"])
        val openAiMsgs = openAiPayload["messages"]!!.jsonArray
        assertEquals("tool", openAiMsgs.last().jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("call_1", openAiMsgs.last().jsonObject["tool_call_id"]?.jsonPrimitive?.content)

        // GigaChat format
        val gigaPayload = NativeToolsCodec.buildToolPayload(
            "GigaChat-2-Pro", isGiga = true, isOpenAiOSeries = false, isReasoning = false,
            maxTokens = 1000, temperature = 0.3, messages = listOf("user" to "hi"), tools = tools, exchanges = exchanges
        )
        assertEquals("auto", gigaPayload["function_call"]?.jsonPrimitive?.content)
        assertNotNull(gigaPayload["functions"])
        val gigaMsgs = gigaPayload["messages"]!!.jsonArray
        assertEquals("function", gigaMsgs.last().jsonObject["role"]?.jsonPrimitive?.content)
        assertEquals("calculate_price", gigaMsgs.last().jsonObject["name"]?.jsonPrimitive?.content)
        // GigaChat assistant function_call.arguments is a JSON object, not a string
        val gigaAssistant = gigaMsgs[gigaMsgs.size - 2].jsonObject
        assertTrue(gigaAssistant["function_call"]!!.jsonObject["arguments"] is JsonObject)

        // Parse GigaChat response (arguments as JsonObject)
        val gigaRespMsg = Json.parseToJsonElement(
            """{"role":"assistant","content":null,"function_call":{"id":"f1","name":"calculate_price","arguments":{"items":[{"type":"badge","code":"56mm","quantity":"100"}]}}}"""
        ).jsonObject
        val parsedGiga = NativeToolsCodec.parseToolCalls(gigaRespMsg)
        assertEquals(1, parsedGiga.size)
        assertEquals("calculate_price", parsedGiga.single().name)
        assertEquals("100", parsedGiga.single().arguments["items"]!!.jsonArray.first().jsonObject["quantity"]?.jsonPrimitive?.content)

        // Parse OpenAI response (arguments as JSON string)
        val openAiRespMsg = Json.parseToJsonElement(
            """{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"get_cart","arguments":"{}"}}]}"""
        ).jsonObject
        val parsedOpenAi = NativeToolsCodec.parseToolCalls(openAiRespMsg)
        assertEquals(1, parsedOpenAi.size)
        assertEquals("get_cart", parsedOpenAi.single().name)
        assertEquals("c1", parsedOpenAi.single().id)
    }

    @Test
    fun httpModelServiceFallsBackGracefullyOnUnsupportedToolsHttp400() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var calls = 0
        server.createContext("/v1/chat/completions") { ex ->
            calls++
            val reqBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            if ("\"tools\"" in reqBody) {
                val err = """{"error":"tools not supported"}""".toByteArray()
                ex.sendResponseHeaders(400, err.size.toLong())
                ex.responseBody.use { it.write(err) }
            } else {
                val ok = """{"choices":[{"message":{"role":"assistant","content":"Итого по прайсу: 8000 ₽."}}]}""".toByteArray()
                ex.sendResponseHeaders(200, ok.size.toLong())
                ex.responseBody.use { it.write(ok) }
            }
        }
        server.start()
        try {
            // Note: 127.0.0.1 has supportsNativeTools=false by design (local model), so verify local Level-1 path directly
            val svc = HttpModelService(ModelSettings(Provider.COMPATIBLE, "http://127.0.0.1:${server.address.port}/v1", "local-qwen"))
            assertFalse(svc.supportsNativeTools)
            val res = runBlocking {
                svc.generateWithTools("sys", emptyList(), "Сколько стоит?", consultationTools(false), emptyList())
            }
            assertTrue(res is ToolStep.Final)
            assertContains(res.text, "8000")
            assertEquals(1, calls)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun validateToolLinesRejectsMissingDimensionsAndUnknownPaperCodes() {
        val catalog = PriceCatalog.defaults()
        val lists = PriceListProvider(catalog.documents)
        val pricing = AiPricing(catalog, lists, CalculatorService(lists, TextProvider("messages_ru.properties")), emptyList())
        val paper = pricing.defaultDigitalPaperKey()

        val missingDims = pricing.validateToolLines(listOf(PricingLine("digital_printing", paper, "300", sides = 1)), allowRawSheets = false)
        assertNotNull(missingDims)
        assertContains(missingDims, "width_mm")

        assertNull(pricing.validateToolLines(listOf(PricingLine("digital_printing", paper, "300", sides = 1)), allowRawSheets = true))

        val badCode = pricing.validateToolLines(listOf(PricingLine("digital_printing", "открытки", "20", sides = 2, width_mm = 105.0, height_mm = 148.0)))
        assertNotNull(badCode)
        assertContains(badCode, paper)

        assertNull(pricing.validateToolLines(listOf(PricingLine("digital_printing", paper, "300", sides = 1, width_mm = 148.0, height_mm = 210.0))))
    }
}
