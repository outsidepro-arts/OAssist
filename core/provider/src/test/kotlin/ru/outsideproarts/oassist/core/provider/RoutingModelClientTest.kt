package ru.outsideproarts.oassist.core.provider

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.ResponseAdapterAttributeKey
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.data.secret.SecretStore
import ru.outsideproarts.oassist.core.model.ModelCapability
import ru.outsideproarts.oassist.core.model.ModelFetchScheme
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.model.ProviderPreset
import ru.outsideproarts.oassist.core.model.ProviderProfile

/**
 * Универсальный роутинг проводного протокола: фикс протокола профиля — одна
 * попытка, авто-резолв — фолбэк по 404/405 (нет такого эндпоинта протокола),
 * per-model override побеждает фикс профиля.
 */
class RoutingModelClientTest {

    @Test
    fun resolvedProtocolHonorsDeclaredEndpointsOfTheProfile() = runTest {
        var metadata: ru.outsideproarts.oassist.core.model.ModelInfo? = null
        val engine = http { respond("""{"data":[]}""", headers = headersOf("Content-Type", "application/json")) }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, modelInfo = { metadata })
            // Кастомный шлюз заявляет только chat/completions для gemini-модели:
            // провод обязан уйти в заявленный путь, а не гадаться по имени
            // (живой кейс Polza: google/gemini-* на OpenAI-совместимом API).
            metadata = ru.outsideproarts.oassist.core.model.ModelInfo(
                "google/gemini-3.8-flash", catalogEndpoints = listOf("/api/v1/chat/completions"),
            )
            assertEquals(ModelProtocol.OPENAI_COMPLETIONS, client.resolvedProtocol("google/gemini-3.8-flash"))
        } finally { engine.close() }
    }

    @Test
    fun declaredFileSupportPrefersProviderListingFacts() = runTest {
        var metadata: ru.outsideproarts.oassist.core.model.ModelInfo? = null
        val engine = http { respond("""{"data":[]}""", headers = headersOf("Content-Type", "application/json")) }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, modelInfo = { metadata })
            // Факты провайдерского листинга — главный источник поддержки входа.
            metadata = ru.outsideproarts.oassist.core.model.ModelInfo(
                "google/gemini-3.8-flash", inputModalities = setOf("text", "video", "file"),
            )
            assertEquals(
                ru.outsideproarts.oassist.core.provider.ModelFileSupport(
                    attachment = true, inputModalities = setOf("text", "video", "file"), trustedForDelivery = true,
                ),
                client.declaredFileSupport("google/gemini-3.8-flash"),
            )
            // Листинг без модальностей — «нет фактов»: путь дальше (models.dev) молчит.
            metadata = ru.outsideproarts.oassist.core.model.ModelInfo("m")
            assertNull(client.declaredFileSupport("m"))
        } finally { engine.close() }
    }

    @Test
    fun noListingProfilesTrustCatalogFactsForVideoDelivery() = runBlocking {
        // Профиль с ручным вводом моделей (fetchScheme NONE): листинга нет вовсе,
        // каталог — единственный источник фактов, и его видео-факт открывает
        // доставку (отказ провайдера отрабатывает повтор без вложений).
        val catalogEngine = MockEngine {
            respond(
                """{"google":{"models":{"gemini-4-argon":{"attachment":true,"modalities":{"input":["text","video"]}}}}}""",
                headers = headersOf("Content-Type", "application/json"),
            )
        }
        val modelsDev = ru.outsideproarts.oassist.core.provider.modelsdev.ModelsDevCatalog(
            HttpClient(catalogEngine),
            object : ru.outsideproarts.oassist.core.provider.modelsdev.ModelsDevCache {
                var snapshot: ru.outsideproarts.oassist.core.provider.modelsdev.ModelsDevSnapshot? = null
                override suspend fun read(providerKey: String) = snapshot
                override suspend fun write(
                    providerKey: String,
                    snapshot: ru.outsideproarts.oassist.core.provider.modelsdev.ModelsDevSnapshot,
                ) {
                    this.snapshot = snapshot
                }
            },
        )
        val engine = http { respond("""{"data":[]}""", headers = headersOf("Content-Type", "application/json")) }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null).copy(fetchScheme = ModelFetchScheme.NONE), emptySecrets, engine,
                modelInfo = { null }, modelsDev = modelsDev)
            val support = client.declaredFileSupport("google/gemini-4-argon")
            assertTrue(support.declaredVideo())
        } finally {
            engine.close()
            catalogEngine.close()
        }
    }

    @Test
    fun fetchedNonChatModelIsRejectedBeforeProbeAndStreamDespiteOverride() = runTest {
        var requests = 0
        val engine = http {
            requests++
            respond("""{"data":[{"id":"m","type":"classification"}]}""", headers = headersOf("Content-Type", "application/json"))
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, protocolOverride = { ModelProtocol.ANTHROPIC_MESSAGES })
            client.fetchModels()
            val probeError = runCatching { client.probeCapabilities("m") }.exceptionOrNull()
            val streamError = runCatching { client.chatCompletionStream("m", emptyList(), emptyList(), false).collect() }.exceptionOrNull()
            for (error in listOf(probeError, streamError)) {
                assertTrue(error is ProviderError.InvalidInput)
                assertEquals(ProviderError.InvalidInput.Reason.MODEL_NOT_CHAT_COMPATIBLE, (error as ProviderError.InvalidInput).reason)
            }
            assertEquals(1, requests)
        } finally { engine.close() }
    }

    @Test
    fun runtimeReadsCurrentCatalogMetadataAndKeepsUnknownModelsUsable() = runTest {
        var requests = 0
        var metadata: ru.outsideproarts.oassist.core.model.ModelInfo? = null
        val engine = http {
            requests++
            respond(anthropicProbeOk, headers = headersOf("Content-Type", "application/json"))
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(ModelProtocol.ANTHROPIC_MESSAGES), emptySecrets, engine, modelInfo = { metadata })
            client.probeCapabilities("m")
            val allowedRequests = requests
            assertTrue(allowedRequests > 0)
            metadata = ru.outsideproarts.oassist.core.model.ModelInfo("m", purpose = "embedding")
            assertTrue(runCatching { client.probeCapabilities("m") }.exceptionOrNull() is ProviderError.InvalidInput)
            assertTrue(runCatching { client.chatCompletionStream("m", emptyList(), emptyList(), false).collect() }.exceptionOrNull() is ProviderError.InvalidInput)
            assertEquals(allowedRequests, requests)
            metadata = ru.outsideproarts.oassist.core.model.ModelInfo("m", purpose = "future")
            client.probeCapabilities("m")
            assertTrue(requests > allowedRequests)
        } finally { engine.close() }
    }

    private val emptySecrets = object : SecretStore {
        override suspend fun putPair(firstAlias: String, first: CharArray?, secondAlias: String, second: CharArray?) {
            error("Pair writes are not used by this test")
        }
        override suspend fun getPair(firstAlias: String?, secondAlias: String?): Pair<CharArray?, CharArray?> =
            firstAlias?.let { get(it) } to secondAlias?.let { get(it) }
        override suspend fun put(alias: String, plaintext: CharArray) = Unit
        override suspend fun get(alias: String): CharArray? = null
        override suspend fun contains(alias: String): Boolean = false
        override suspend fun delete(alias: String) = Unit
        override suspend fun clearAll() = Unit
        override suspend fun aliases(): List<String> = emptyList()
    }

    private val anthropicProbeOk =
        """{"type":"message","content":[{"type":"text","text":"hi"}],"stop_reason":"end_turn"}"""

    private val geminiProbeOk =
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"hi"}]},"finishReason":"STOP"}]}"""

    private fun profile(protocol: ModelProtocol?, baseUrl: String = "https://h.test") = ProviderProfile(
        id = "p",
        name = "P",
        preset = ProviderPreset.CUSTOM,
        baseUrl = baseUrl,
        protocol = protocol,
    )

    private class SseMockEngine(config: MockEngineConfig) : MockEngine(config) {
        override val supportedCapabilities: Set<HttpClientEngineCapability<out Any>> =
            super.supportedCapabilities + SSECapability

        @OptIn(InternalAPI::class)
        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val response = super.execute(data)
            val body = response.body as? ByteReadChannel ?: return response
            val adapted = data.attributes.getOrNull(ResponseAdapterAttributeKey)?.adapt(
                data, response.statusCode, response.headers, body, data.body, response.callContext,
            ) ?: return response
            return HttpResponseData(response.statusCode, response.requestTime, response.headers,
                response.version, adapted, response.callContext)
        }
    }

    private fun http(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient =
        HttpClient(SseMockEngine(MockEngineConfig().apply { requestHandlers.add(handler) })) {
            expectSuccess = true
            install(io.ktor.client.plugins.contentnegotiation.ContentNegotiation) { json(ProviderJson) }
            install(io.ktor.client.plugins.sse.SSE)
        }

    @Test
    fun geminiPromptBlock_stopsRoutingAndRetry() = runTest {
        for (reason in listOf("SAFETY", "BLOCKLIST", "ModelProtocolUnsupported")) {
            var requests = 0
            val engine = http {
                requests++
                respond("""data: {"promptFeedback":{"blockReason":"$reason","blockReasonMessage":"ModelProtocolUnsupported 503"},"usageMetadata":{"promptTokenCount":3}}

""", HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
            }
            try {
                val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                    profile(null), emptySecrets, engine)
                val chunks = mutableListOf<ChatChunk>()
                val source = { client.chatCompletionStream("gemini-test", emptyList()) }
                val error = runCatching { source().retryEarlyFailure(delayMs = 0, resubscribe = source).collect { chunks += it } }.exceptionOrNull()
                assertEquals(reason, (ProviderError.from(error!!) as ProviderError.PromptBlocked).reason)
                assertEquals(1, requests)
                assertTrue(chunks.isEmpty())
            } finally { engine.close() }
        }
    }

    @Test
    fun geminiFeedbackWithoutBlock_preservesContentAndEof() = runTest {
        for ((feedback, finish) in listOf("{}" to "STOP", "{\"blockReason\":\"BLOCK_REASON_UNSPECIFIED\"}" to null)) {
            val engine = http {
                val finishField = finish?.let { ",\"finishReason\":\"$it\"" }.orEmpty()
                respond("""data: {"promptFeedback":$feedback,"candidates":[{"content":{"parts":[{"text":"hello"}]}$finishField}]}

""", HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
            }
            try {
                val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                    profile(null), emptySecrets, engine)
                val chunks = client.chatCompletionStream("gemini-test", emptyList()).toList()
                assertEquals("hello", chunks.filterIsInstance<ChatChunk.Content>().single().delta)
                assertEquals(finish == null, chunks.filterIsInstance<ChatChunk.Finish>().single().abrupt)
            } finally { engine.close() }
        }
    }

    @Test
    fun fixedProtocol_failsWithoutPermutation_on404() = runTest {
        var requests = 0
        val engine = http {
            requests++
            respond("missing", status = HttpStatusCode.NotFound)
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics, profile(ModelProtocol.ANTHROPIC_MESSAGES), emptySecrets, engine)
            val result = runCatching { client.probeCapabilities("m") }
            assertTrue("expected failure, got $result", result.isFailure)
            assertEquals(1, requests)
        } finally {
            engine.close()
        }
    }

    @Test
    fun unknownModel_reachesGeminiAndLearnsRoute() = runTest {
        val paths = mutableListOf<String>()
        val engine = http { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/v1/messages" -> assertEquals("test-key", request.headers["x-api-key"])
                "/v1/models/opaque-model:generateContent" -> assertEquals("test-key", request.headers["x-goog-api-key"])
                else -> assertEquals("Bearer test-key", request.headers["Authorization"])
            }
            if (request.url.encodedPath.endsWith(":generateContent")) {
                respond(geminiProbeOk, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
            } else {
                respond("missing", HttpStatusCode.NotFound)
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null, "https://h.test/v1"), emptySecrets, engine,
                overrides = ProviderAuth(apiKey = "test-key".toCharArray()))
            assertEquals(setOf(ModelCapability.TOOLS), client.probeCapabilities("opaque-model"))
            assertEquals(listOf("/v1/chat/completions", "/v1/messages", "/v1/responses",
                "/v1/models/opaque-model:generateContent"), paths)
            paths.clear()
            assertEquals(setOf(ModelCapability.TOOLS), client.probeCapabilities("opaque-model"))
            assertEquals(listOf("/v1/models/opaque-model:generateContent"), paths)
        } finally {
            engine.close()
        }
    }

    @Test
    fun unknownModel_streamReachesGeminiAndLearnsRoute() = runTest {
        val paths = mutableListOf<String>()
        val engine = http { request ->
            paths += request.url.encodedPath
            if (request.url.encodedPath.endsWith(":streamGenerateContent")) {
                respond("data: $geminiProbeOk\n\n", HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
            } else {
                respond("missing", HttpStatusCode.NotFound)
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine)
            assertTrue(client.chatCompletionStream("opaque-model", emptyList()).toList().isNotEmpty())
            assertEquals(listOf("/chat/completions", "/messages", "/responses",
                "/models/opaque-model:streamGenerateContent"), paths)
            paths.clear()
            assertTrue(client.chatCompletionStream("opaque-model", emptyList()).toList().isNotEmpty())
            assertEquals(listOf("/models/opaque-model:streamGenerateContent"), paths)
        } finally {
            engine.close()
        }
    }

    @Test
    fun stream_authErrorAndCancellationDoNotFallBack() = runTest {
        for (cancel in listOf(false, true)) {
            var requests = 0
            val engine = http {
                requests++
                if (cancel) throw CancellationException("cancelled")
                respond("unauthorized", HttpStatusCode.Unauthorized)
            }
            try {
                val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                    profile(null), emptySecrets, engine)
                val error = runCatching { client.chatCompletionStream("opaque-model", emptyList()).toList() }.exceptionOrNull()
                assertTrue(if (cancel) error is CancellationException else error != null)
                assertEquals(1, requests)
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun stream_protocolErrorAfterChunkDoesNotFallBack() = runTest {
        var requests = 0
        val engine = http {
            requests++
            respond("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\n" +
                "data: {\"error\":{\"message\":\"ModelProtocolUnsupported\"}}\n\n",
                HttpStatusCode.OK, headersOf("Content-Type", "text/event-stream"))
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine)
            var chunks = 0
            val error = runCatching {
                client.chatCompletionStream("opaque-model", emptyList()).collect { chunks++ }
            }.exceptionOrNull()
            assertTrue(error != null && isProtocolUnsupported(error))
            assertTrue(chunks > 0)
            assertEquals(1, requests)
        } finally {
            engine.close()
        }
    }

    @Test
    fun autoProtocol_fallsBackOn404_andLearnsWorkingRoute() = runTest {
        var requests = 0
        var failNext = true
        val engine = http {
            requests++
            if (failNext) {
                failNext = false
                respond("missing", status = HttpStatusCode.NotFound)
            } else {
                respond(anthropicProbeOk, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics, profile(null), emptySecrets, engine)
            // custom-model не распознаётся эвристикой → completions, потом фолбэк на messages.
            assertEquals(setOf(ModelCapability.TOOLS), client.probeCapabilities("custom-model"))
            assertEquals(2, requests)

            // Выученный маршрут используется сразу, без повторного фолбэка.
            requests = 0
            assertEquals(setOf(ModelCapability.TOOLS), client.probeCapabilities("custom-model"))
            assertEquals(1, requests)
        } finally {
            engine.close()
        }
    }

    @Test
    fun manualOverride_afterLearning_controlsProbeAndStream() = runTest {
        var manual: ModelProtocol? = null
        val paths = mutableListOf<String>()
        val engine = http { request ->
            paths += request.url.encodedPath
            when {
                paths.size == 1 -> respond("missing", status = HttpStatusCode.NotFound)
                request.url.encodedPath == "/messages" -> respond(
                    anthropicProbeOk, status = HttpStatusCode.OK,
                    headers = headersOf("Content-Type", "application/json"),
                )
                paths.size == 3 -> respond("tools not accepted", status = HttpStatusCode.BadRequest)
                else -> respond(
                    "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}}]}\n\ndata: [DONE]\n\n",
                    status = HttpStatusCode.OK, headers = headersOf("Content-Type", "text/event-stream"),
                )
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, protocolOverride = { manual })
            client.probeCapabilities("custom-model")
            manual = ModelProtocol.OPENAI_COMPLETIONS
            client.probeCapabilities("custom-model")
            assertTrue(client.chatCompletionStream("custom-model", emptyList()).toList().isNotEmpty())
            assertEquals(listOf("/chat/completions", "/messages", "/chat/completions", "/chat/completions"), paths)
            manual = null
            client.probeCapabilities("custom-model")
            assertEquals("/messages", paths.last())
        } finally {
            engine.close()
        }
    }

    @Test
    fun lateAutomaticProbe_cannotOverrideManualChoice() = runTest {
        var manual: ModelProtocol? = null
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val paths = mutableListOf<String>()
        val engine = http { request ->
            paths += request.url.encodedPath
            when (paths.size) {
                1 -> respond("missing", status = HttpStatusCode.NotFound)
                2 -> {
                    started.complete(Unit)
                    release.await()
                    respond(anthropicProbeOk, status = HttpStatusCode.OK,
                        headers = headersOf("Content-Type", "application/json"))
                }
                else -> respond("tools not accepted", status = HttpStatusCode.BadRequest)
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, protocolOverride = { manual })
            val oldProbe = async { client.probeCapabilities("custom-model") }
            started.await()
            manual = ModelProtocol.OPENAI_COMPLETIONS
            client.probeCapabilities("custom-model")
            release.complete(Unit)
            oldProbe.await()
            client.probeCapabilities("custom-model")
            assertEquals(listOf("/chat/completions", "/messages", "/chat/completions", "/chat/completions"), paths)
        } finally {
            release.complete(Unit)
            engine.close()
        }
    }

    @Test
    fun autoProtocol_fallsBackOn405() = runTest {
        var requests = 0
        var failNext = true
        val engine = http {
            requests++
            if (failNext) {
                failNext = false
                respond("wrong verb", status = HttpStatusCode.MethodNotAllowed)
            } else {
                respond(anthropicProbeOk, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
            }
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics, profile(null), emptySecrets, engine)
            assertEquals(setOf(ModelCapability.TOOLS), client.probeCapabilities("custom-model"))
            assertEquals(2, requests)
        } finally {
            engine.close()
        }
    }

    @Test
    fun fixedProtocol_perModelOverride_wins() = runTest {
        val paths = mutableListOf<String>()
        val engine = http {
            paths += it.url.encodedPath
            respond("tools not accepted", status = HttpStatusCode.BadRequest)
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(ModelProtocol.ANTHROPIC_MESSAGES),
                emptySecrets,
                engine,
                protocolOverride = { ModelProtocol.OPENAI_COMPLETIONS },
            )
            assertEquals(emptySet<ModelCapability>(), client.probeCapabilities("m"))
            assertEquals(listOf("/chat/completions"), paths)
        } finally {
            engine.close()
        }
    }

    @Test
    fun googlePreset_withoutProtocol_fetchesCatalogWithNativeAuth() = runTest {
        val secrets = object : SecretStore by emptySecrets {
            override suspend fun get(alias: String): CharArray? =
                if (alias == "google-key") "test-google-key".toCharArray() else null
        }
        val engine = http { request ->
            assertEquals("https://generativelanguage.googleapis.com/v1beta/models", request.url.toString().substringBefore('?'))
            assertEquals(setOf("pageSize"), request.url.parameters.names())
            assertEquals("100", request.url.parameters["pageSize"])
            assertEquals("test-google-key", request.headers["x-goog-api-key"])
            assertNull(request.headers["Authorization"])
            respond(
                """{"models":[{"name":"models/gemini-test","displayName":"Gemini Test"}]}""",
                status = HttpStatusCode.OK,
                headers = headersOf("Content-Type", "application/json"),
            )
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null, ProviderPreset.GOOGLE.defaultBaseUrl()!!).copy(
                    preset = ProviderPreset.GOOGLE,
                    apiKeyRef = "google-key",
                ),
                secrets,
                engine,
            )
            assertEquals(listOf("gemini-test"), client.fetchModels().map { it.id })
        } finally {
            engine.close()
        }
    }

    @Test
    fun googlePreset_withoutProtocol_usesGeminiForUnrecognizedModelId() = runTest {
        val paths = mutableListOf<String>()
        val engine = http { request ->
            paths += request.url.encodedPath
            assertEquals("test-google-key", request.headers["x-goog-api-key"])
            assertNull(request.headers["Authorization"])
            respond("tools not accepted", status = HttpStatusCode.BadRequest)
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null, ProviderPreset.GOOGLE.defaultBaseUrl()!!).copy(preset = ProviderPreset.GOOGLE),
                emptySecrets,
                engine,
                overrides = ProviderAuth(apiKey = "test-google-key".toCharArray()),
            )
            assertEquals(emptySet<ModelCapability>(), client.probeCapabilities("opaque-model"))
            assertEquals(listOf("/v1beta/models/opaque-model:generateContent"), paths)
        } finally {
            engine.close()
        }
    }

    @Test
    fun googlePreset_explicitProtocol_takesPrecedence() = runTest {
        val engine = http { request ->
            assertEquals("/v1beta/openai/models", request.url.encodedPath)
            assertEquals("Bearer test-google-key", request.headers["Authorization"])
            assertNull(request.headers["x-goog-api-key"])
            respond("""{"data":[]}""", status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(ModelProtocol.OPENAI_COMPLETIONS, "https://generativelanguage.googleapis.com/v1beta/openai")
                    .copy(preset = ProviderPreset.GOOGLE),
                emptySecrets,
                engine,
                overrides = ProviderAuth(apiKey = "test-google-key".toCharArray()),
            )
            assertTrue(client.fetchModels().isEmpty())
        } finally {
            engine.close()
        }
    }

    @Test
    fun autoPresets_fetchCatalogWithBearerAuth() = runTest {
        for (preset in listOf(ProviderPreset.CUSTOM, ProviderPreset.OPENCODE)) {
            val engine = http { request ->
                assertEquals("/v1/models", request.url.encodedPath)
                assertEquals("Bearer test-key", request.headers["Authorization"])
                assertNull(request.headers["x-goog-api-key"])
                respond("""{"data":[]}""", status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
            }
            try {
                val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                    profile(null, "https://h.test/v1").copy(preset = preset),
                    emptySecrets,
                    engine,
                    overrides = ProviderAuth(apiKey = "test-key".toCharArray()),
                )
                assertTrue(client.fetchModels().isEmpty())
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun fetchModels_noneCatalog_sendsNoRequest() = runTest {
        var requests = 0
        val engine = http {
            requests++
            respond("""{"data":[]}""", status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null).copy(fetchScheme = ModelFetchScheme.NONE),
                emptySecrets,
                engine,
            )
            assertEquals(emptyList<Any>(), client.fetchModels())
            assertEquals(0, requests)
        } finally {
            engine.close()
        }
    }

    @Test
    fun autoProtocol_heuristicRoutesByModelId() = runTest {
        val paths = mutableListOf<String>()
        val engine = http {
            paths += it.url.encodedPath
            respond("tools not accepted", status = HttpStatusCode.BadRequest)
        }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics, profile(null), emptySecrets, engine)
            assertEquals(emptySet<ModelCapability>(), client.probeCapabilities("gemini-2.5-flash"))
            assertEquals(listOf("/models/gemini-2.5-flash:generateContent"), paths)
        } finally {
            engine.close()
        }
    }

    @Test
    fun resolvedProtocol_reportsProtocolTheRequestWillUse() = runTest {
        var manual: ModelProtocol? = null
        val engine = http { respond("unused", status = HttpStatusCode.NotFound) }
        try {
            val client = ModelClient.create(ru.outsideproarts.oassist.core.model.diagnostics.Diagnostics,
                profile(null), emptySecrets, engine, protocolOverride = { manual })
            // Авто-резолв: override каталога → эвристика по id.
            assertEquals(ModelProtocol.ANTHROPIC_MESSAGES, client.resolvedProtocol("claude-sonnet"))
            assertEquals(ModelProtocol.GEMINI_GENERATE, client.resolvedProtocol("gemini-2.5-flash"))
            assertEquals(ModelProtocol.OPENAI_COMPLETIONS, client.resolvedProtocol("deepseek-v4"))
            // Ручной override важнее эвристики.
            manual = ModelProtocol.OPENAI_RESPONSES
            assertEquals(ModelProtocol.OPENAI_RESPONSES, client.resolvedProtocol("claude-sonnet"))
        } finally {
            engine.close()
        }
    }
}
