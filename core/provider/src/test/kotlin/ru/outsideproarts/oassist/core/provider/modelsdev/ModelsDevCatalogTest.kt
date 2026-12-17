package ru.outsideproarts.oassist.core.provider.modelsdev

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.outsideproarts.oassist.core.provider.ModelFileSupport
import ru.outsideproarts.oassist.core.provider.opencode.catalogKey

class ModelsDevCatalogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fixture = """
        {
          "opencode": {
            "npm": "@ai-sdk/openai-compatible",
            "models": {
              "claude-opus-4-8": {
                "name": "Claude Opus 4.8",
                "provider": {"npm": "@ai-sdk/anthropic"},
                "attachment": true,
                "modalities": {"input": ["text", "image", "pdf"], "output": ["text"]}
              },
              "gpt-5.5": {
                "name": "GPT-5.5",
                "provider": {"npm": "@ai-sdk/openai"},
                "attachment": false,
                "modalities": {"input": ["text"]}
              },
              "glm-5.3": {"name": "GLM-5.3"}
            }
          },
          "opencode-go": {
            "npm": "@ai-sdk/openai-compatible",
            "models": {
              "qwen3.7-max": {"name": "Qwen3.7 Max", "provider": {"npm": "@ai-sdk/anthropic"}}
            }
          }
        }
    """.trimIndent()

    private class FakeCache(
        var snapshot: ModelsDevSnapshot? = null,
        var writes: Int = 0,
        var index: ModelsDevIndexSnapshot? = null,
        var indexWrites: Int = 0,
    ) : ModelsDevCache {
        /** Начальное значение — «кэш до первого обновления» для любого ключа. */
        private val initial = snapshot
        private val byKey = mutableMapOf<String, ModelsDevSnapshot>()

        override suspend fun read(providerKey: String): ModelsDevSnapshot? = byKey[providerKey] ?: initial
        override suspend fun write(providerKey: String, snapshot: ModelsDevSnapshot) {
            writes += 1
            byKey[providerKey] = snapshot
            this.snapshot = snapshot
        }

        override suspend fun readIndex(): ModelsDevIndexSnapshot? = index
        override suspend fun writeIndex(snapshot: ModelsDevIndexSnapshot) {
            indexWrites += 1
            this.index = snapshot
        }
    }

    @Test
    fun extractSlice_readsNpmAndNames() {
        val slice = ModelsDevCatalog.extractSlice(fixture, "opencode")!!

        assertEquals("@ai-sdk/anthropic", slice.npmByModelId["claude-opus-4-8"])
        assertEquals("@ai-sdk/openai", slice.npmByModelId["gpt-5.5"])
        assertEquals(null, slice.npmByModelId["glm-5.3"])
        assertEquals("Claude Opus 4.8", slice.nameByModelId["claude-opus-4-8"])
        assertEquals("GLM-5.3", slice.nameByModelId["glm-5.3"])
    }

    @Test
    fun extractSlice_readsAttachmentAndModalities() {
        val slice = ModelsDevCatalog.extractSlice(fixture, "opencode")!!

        assertEquals(true, slice.attachmentByModelId["claude-opus-4-8"])
        assertEquals(false, slice.attachmentByModelId["gpt-5.5"])
        // Модели без полей каталога не получают записей — «нет данных», не «нет поддержки».
        assertNull(slice.attachmentByModelId["glm-5.3"])
        assertEquals(setOf("text", "image", "pdf"), slice.modalitiesByModelId["claude-opus-4-8"])
        assertEquals(setOf("text"), slice.modalitiesByModelId["gpt-5.5"])
        assertNull(slice.modalitiesByModelId["glm-5.3"])
    }

    @Test
    fun extractSlice_skipsMalformedFieldTypes() {
        val body = """
            {
              "opencode": {
                "models": {
                  "weird": {
                    "name": ["not", "a", "string"],
                    "provider": "not-an-object",
                    "attachment": {"oops": true},
                    "modalities": "oops"
                  },
                  "mixed": {"modalities": {"input": ["text", {"x": 1}]}},
                  "ok": {"name": "OK", "attachment": true, "modalities": {"input": ["text"]}}
                }
              }
            }
        """.trimIndent()

        val slice = ModelsDevCatalog.extractSlice(body, "opencode")!!

        // Кривые типы полей — «нет данных» по этой модели, срез не рушится.
        assertNull(slice.nameByModelId["weird"])
        assertNull(slice.npmByModelId["weird"])
        assertNull(slice.attachmentByModelId["weird"])
        assertNull(slice.modalitiesByModelId["weird"])
        // Не-примитив в элементах input пропускается, примитивы остаются.
        assertEquals(setOf("text"), slice.modalitiesByModelId["mixed"])
        // Остальные модели среза целы.
        assertEquals("OK", slice.nameByModelId["ok"])
        assertEquals(true, slice.attachmentByModelId["ok"])
        assertEquals(setOf("text"), slice.modalitiesByModelId["ok"])
    }

    @Test
    fun extractSlice_badJson_returnsNull() {
        assertNull(ModelsDevCatalog.extractSlice("<html>oops</html>", "opencode"))
        assertNull(ModelsDevCatalog.extractSlice(fixture, "unknown-provider"))
        // Кривые узлы провайдера/моделей — null без исключения: каталог не
        // должен рушить маршрутизацию протокола и запросы.
        assertNull(ModelsDevCatalog.extractSlice("""{"opencode": "oops"}""", "opencode"))
        assertNull(ModelsDevCatalog.extractSlice("""{"opencode": {"models": 42}}""", "opencode"))
        assertNull(ModelsDevCatalog.extractSlice("""{"opencode": {"models": "oops"}}""", "opencode"))
    }

    @Test
    fun npmFor_freshCache_servesWithoutNetwork() = runTest {
        var fetched = 0
        val engine = MockEngine {
            fetched += 1
            respond(fixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val cache = FakeCache(ModelsDevSnapshot(updatedAtEpochMs = 900_000L, npmByModelId = mapOf("m1" to "@ai-sdk/anthropic")))
        val catalog = ModelsDevCatalog(HttpClient(engine), cache, now = { 1_000_000L })

        assertEquals("@ai-sdk/anthropic", catalog.npmFor("opencode", "m1"))
        assertEquals(0, fetched)
    }

    @Test
    fun npmFor_staleCache_refetchesAndPersists() = runBlocking {
        val engine = MockEngine {
            respond(fixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val cache = FakeCache(ModelsDevSnapshot(updatedAtEpochMs = 0L, npmByModelId = mapOf("old" to "@ai-sdk/mistral")))
        val catalog = ModelsDevCatalog(HttpClient(engine), cache, now = { ModelsDevCatalog.TTL_MS + 1_000_000L })

        assertEquals("@ai-sdk/anthropic", catalog.npmFor("opencode", "claude-opus-4-8"))
        assertEquals(1, cache.writes)
        assertEquals("@ai-sdk/openai", cache.snapshot?.npmByModelId?.get("gpt-5.5"))
    }

    @Test
    fun npmFor_fetchFails_fallsBackToStaleCache() = runBlocking {
        val engine = MockEngine { respond("oops", status = HttpStatusCode.InternalServerError) }
        val cache = FakeCache(ModelsDevSnapshot(updatedAtEpochMs = 0L, npmByModelId = mapOf("old" to "@ai-sdk/mistral")))
        val catalog = ModelsDevCatalog(HttpClient(engine), cache, now = { ModelsDevCatalog.TTL_MS + 1_000_000L })

        assertEquals("@ai-sdk/mistral", catalog.npmFor("opencode", "old"))
        assertNull(catalog.npmFor("opencode", "claude-opus-4-8"))
        assertEquals(0, cache.writes)
    }

    @Test
    fun catalog_refreshesMemoryAfterTtlAndFailureBackoff_andPersistsRecovery() = runBlocking {
        var time = 1_000_000L
        var requests = 0
        var failing = false
        val engine = MockEngine {
            requests++
            val body = if (failing) "invalid" else if (requests >= 3) fixture.replace("GPT-5.5", "Updated") else fixture
            respond(body, headers = headersOf("Content-Type", "application/json"))
        }
        val disk = FileModelsDevCache(tmp.root)
        val catalog = ModelsDevCatalog(HttpClient(engine), disk, now = { time })

        assertEquals("GPT-5.5", catalog.namesFor("opencode")["gpt-5.5"])
        time += ModelsDevCatalog.TTL_MS
        failing = true
        assertEquals("@ai-sdk/openai", catalog.npmFor("opencode", "gpt-5.5"))
        assertEquals(2, requests)
        time += ModelsDevCatalog.FAILURE_BACKOFF_MS - 1
        assertEquals("GPT-5.5", catalog.namesFor("opencode")["gpt-5.5"])
        assertEquals(2, requests)
        time++
        failing = false
        assertEquals("Updated", catalog.namesFor("opencode")["gpt-5.5"])
        assertEquals(3, requests)
        assertEquals(time, disk.read("opencode")?.updatedAtEpochMs)

        val reopened = ModelsDevCatalog(HttpClient(engine), FileModelsDevCache(tmp.root), now = { time })
        assertEquals("@ai-sdk/openai", reopened.npmFor("opencode", "gpt-5.5"))
        assertEquals(3, requests)
    }

    @Test
    fun concurrentStaleRequests_shareRefresh() = runBlocking {
        withTimeout(5_000) {
            var time = 1_000_000L
            var requests = 0
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val engine = MockEngine {
                requests++
                if (requests == 2) {
                    entered.complete(Unit)
                    release.await()
                }
                respond(fixture, headers = headersOf("Content-Type", "application/json"))
            }
            val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { time })
            catalog.namesFor("opencode")
            time += ModelsDevCatalog.TTL_MS
            try {
                val first = async { catalog.namesFor("opencode") }
                entered.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) { catalog.npmFor("opencode", "gpt-5.5") }
                release.complete(Unit)
                assertEquals("GPT-5.5", first.await()["gpt-5.5"])
                assertEquals("@ai-sdk/openai", second.await())
                assertEquals(2, requests)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun fileSupportFor_declaredSupportOrNullWithoutData() = runBlocking {
        val engine = MockEngine {
            respond(fixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        val declared = catalog.fileSupportFor("opencode", "claude-opus-4-8")
        assertEquals(setOf("text", "image", "pdf"), declared?.inputModalities)
        assertEquals(true, declared?.attachment)

        val textOnly = catalog.fileSupportFor("opencode", "gpt-5.5")
        assertEquals(setOf("text"), textOnly?.inputModalities)
        assertEquals(false, textOnly?.attachment)

        // Модель без полей catalog и неизвестные модели — «нет данных», не «нет поддержки».
        assertNull(catalog.fileSupportFor("opencode", "glm-5.3"))
        assertNull(catalog.fileSupportFor("opencode", "missing-model"))
    }

    private val lookupFixture = """
        {
          "vendor": {
            "api": "https://api.vendor.example/v1",
            "models": {
              "Beam-1.0-501B-A23B": {"attachment": true, "modalities": {"input": ["text"]}},
              "doc-model": {"attachment": true, "modalities": {"input": ["text", "pdf"]}}
            }
          },
          "openai": {
            "models": {
              "gpt-5.4": {"attachment": true, "modalities": {"input": ["text", "image", "pdf"]}}
            }
          },
          "other": {
            "api": "https://api.other.example/v1",
            "models": {
              "doc-model": {"attachment": true, "modalities": {"input": ["text", "pdf"]}},
              "clash": {"attachment": true, "modalities": {"input": ["text"]}},
              "lonely": {"name": "Lonely"}
            }
          },
          "third": {
            "models": {
              "clash": {"attachment": false, "modalities": {"input": ["text"]}},
              "lonely": {"attachment": true, "modalities": {"input": ["text", "video"]}},
              "Twin": {"attachment": true, "modalities": {"input": ["text"]}},
              "twin": {"attachment": false, "modalities": {"input": ["text"]}},
              "Same": {"attachment": true, "modalities": {"input": ["text"]}},
              "same": {"attachment": true, "modalities": {"input": ["text"]}},
              "Mix": {"name": "Mix"},
              "mix": {"attachment": true, "modalities": {"input": ["text", "video"]}}
            }
          }
        }
    """.trimIndent()

    @Test
    fun extractIndex_buildsHostsAndConsensus() {
        val index = ModelsDevCatalog.extractIndex(lookupFixture)

        // Хосты — из полей `api` провайдеров.
        assertEquals("vendor", index.providerKeyByHost["api.vendor.example"])
        assertEquals("other", index.providerKeyByHost["api.other.example"])
        assertNull(index.providerKeyByHost["api.openai.com"])
        // Согласованные факты: одинаковые записи двух срезов сходятся.
        assertEquals(
            ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf")),
            index.supportByModelId["doc-model"],
        )
        assertEquals(
            ModelFileSupport(attachment = true, inputModalities = setOf("text", "image", "pdf")),
            index.supportByModelId["gpt-5.4"],
        )
        // Идентификаторы нормализуются к нижнему регистру.
        assertEquals(setOf("text"), index.supportByModelId["beam-1.0-501b-a23b"]?.inputModalities)
        // Расходящиеся срезы (clash) и тёзки одного среза с разными фактами
        // (twin) — конфликт, записи нет; запись без фактов — записи нет;
        // тёзка с данными из другого среза (third.lonely) — консенсус её
        // включает: стоп-правило шага 1/2, а не консенсуса, ограждает тёзками.
        assertEquals(setOf("clash", "twin"), index.conflictedModelIds)
        assertNull(index.supportByModelId["clash"])
        assertNull(index.supportByModelId["twin"])
        assertEquals(
            ModelFileSupport(attachment = true, inputModalities = setOf("text", "video")),
            index.supportByModelId["lonely"],
        )
    }

    @Test
    fun fileSupportForEndpoint_resolvesHostVendorAndBare() = runBlocking {
        val engine = MockEngine {
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        // Шаг 1: хост из `api`-поля → срез провайдера → имя модели (регистр не важен).
        assertEquals(
            setOf("text"),
            catalog.fileSupportForEndpoint("https://api.vendor.example/v1", "beam-1.0-501b-a23b")?.inputModalities,
        )
        assertEquals(
            setOf("text"),
            catalog.fileSupportForEndpoint("https://api.vendor.example/v1", "Beam-1.0-501B-A23B")?.inputModalities,
        )
        // Шаг 1b: прямой API без `api`-поля каталога — известная таблица хостов.
        assertEquals(
            setOf("text", "image", "pdf"),
            catalog.fileSupportForEndpoint("https://api.openai.com/v1", "gpt-5.4")?.inputModalities,
        )
        // Шаг 2: `vendor/name` → срез вендора.
        assertEquals(
            setOf("text", "pdf"),
            catalog.fileSupportForEndpoint("https://unknown.example/v1", "vendor/doc-model")?.inputModalities,
        )
        // Шаг 3: bare-имя → консенсус по каталогу.
        assertEquals(
            setOf("text", "pdf"),
            catalog.fileSupportForEndpoint("https://unknown.example/v1", "doc-model")?.inputModalities,
        )
        // Конфликт срезов и неизвестные модели — молчим.
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "clash"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "vendor/clash"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "no-such-model"))
    }

    @Test
    fun fileSupportForEndpoint_recordWithoutDataStopsChain() = runBlocking {
        val engine = MockEngine {
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        // Запись есть, но данных о входе нет (только имя) — это «нет данных»:
        // тёзка из другого среза (third.lonely) её подменять не должна.
        assertNull(catalog.fileSupportForEndpoint("https://api.other.example/v1", "lonely"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "other/lonely"))
        // А bare-имя напрямую решает консенсус каталога — тут тёзка и есть цель.
        assertEquals(
            setOf("text", "video"),
            catalog.fileSupportForEndpoint("https://unknown.example/v1", "lonely")?.inputModalities,
        )
    }

    @Test
    fun fileSupportForEndpoint_normalizesHostVendorAndIgnoresMalformedParts() = runBlocking {
        val engine = MockEngine {
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        // Хост эндпоинта и вендор модели сравниваются без учёта регистра.
        assertEquals(
            setOf("text", "image", "pdf"),
            catalog.fileSupportForEndpoint("https://API.OPENAI.COM/v1", "gpt-5.4")?.inputModalities,
        )
        assertEquals(
            setOf("text", "pdf"),
            catalog.fileSupportForEndpoint("https://unknown.example/v1", "Vendor/doc-model")?.inputModalities,
        )
        // Кривые части слэшного id — без гаданий, цепочка кончена.
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "/name"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "vendor/"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "vendor/name/extra"))
        // Кривой/пустой baseUrl не рушит lookup: шаг хоста молча пропускается,
        // bare-имя решает консенсус.
        assertEquals(
            setOf("text", "pdf"),
            catalog.fileSupportForEndpoint("not a url", "doc-model")?.inputModalities,
        )
    }

    @Test
    fun fileSupportForEndpoint_missingVendorFetchesOnceAndBlocksNothing() = runBlocking {
        var requests = 0
        val engine = MockEngine {
            requests += 1
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        // Вендора нет в каталоге: проверка отсутствия — один fetch, дальше
        // negative-кэш (иначе каждый lookup тратил бы 5 МБ и ставил backoff).
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "no-such-vendor/model"))
        assertNull(catalog.fileSupportForEndpoint("https://unknown.example/v1", "no-such-vendor/model"))
        assertEquals(1, requests)

        // Backoff после «ключа нет» не ставится: срезы известных провайдеров
        // обновляются тем же телом (body cache) без новых скачиваний.
        assertEquals(
            setOf("text", "pdf"),
            catalog.fileSupportForEndpoint("https://api.vendor.example/v1", "doc-model")?.inputModalities,
        )
        assertEquals(1, requests)
    }

    @Test
    fun fileSupportFor_sliceNamesakesOneFactOrSilence() = runBlocking {
        val engine = MockEngine {
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        // Тёзки одного среза (ключи разных регистров) с разными фактами —
        // молчим, как и конфликт срезов; одинаковые — факт.
        assertNull(catalog.fileSupportFor("third", "twin"))
        assertEquals(setOf("text"), catalog.fileSupportFor("third", "Same")?.inputModalities)
        // Запись без фактов не участвует: отвечает тёзка с данными (согласовано
        // с extractIndex, где записи без фактов не создаются).
        assertEquals(setOf("text", "video"), catalog.fileSupportFor("third", "MIX")?.inputModalities)
    }

    @Test
    fun missingKeyIsRecheckedAfterTtl() = runBlocking {
        var time = 1_000_000L
        var requests = 0
        val engine = MockEngine {
            requests += 1
            respond(lookupFixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { time })

        // Отсутствие ключа — одна проверка; сразу повторно — без сети.
        assertNull(catalog.snapshotFor("no-such-provider"))
        assertNull(catalog.snapshotFor("no-such-provider"))
        assertEquals(1, requests)

        // После TTL отсутствие перепроверяется: провайдер мог появиться.
        time += ModelsDevCatalog.TTL_MS
        assertNull(catalog.snapshotFor("no-such-provider"))
        assertEquals(2, requests)
    }

    @Test
    fun httpErrorOrEmptyBodyKeepsStaleIndex() = runBlocking {
        for (body in listOf("""{"error":"oops"}""", "{}")) {
            val stale = ModelsDevIndexSnapshot(
                updatedAtEpochMs = 0L,
                providerKeyByHost = mapOf("api.vendor.example" to "vendor"),
                supportByModelId = mapOf("doc-model" to ModelFileSupport(true, setOf("text"))),
            )
            val engine = MockEngine {
                respond(body, status = HttpStatusCode.InternalServerError, headers = headersOf("Content-Type", "application/json"))
            }
            val cache = FakeCache(index = stale)
            val catalog = ModelsDevCatalog(HttpClient(engine), cache, now = { ModelsDevCatalog.TTL_MS + 1_000L })

            // Ошибка шлюза с JSON-телом и пустой каталог — не «свежие данные»:
            // stale-индекс жив, пустой не записан.
            assertEquals(
                setOf("text"),
                catalog.fileSupportForEndpoint("https://api.vendor.example/v1", "doc-model")?.inputModalities,
            )
            assertEquals(0, cache.indexWrites)
        }
    }
    @Test
    fun indexSnapshot_brokenBodyKeepsStaleIndex() = runBlocking {
        val staleHtml = ModelsDevIndexSnapshot(
            updatedAtEpochMs = 0L,
            providerKeyByHost = mapOf("api.vendor.example" to "vendor"),
            supportByModelId = mapOf("doc-model" to ModelFileSupport(true, setOf("text"))),
        )
        var requests = 0
        val engine = MockEngine {
            requests += 1
            respond("<html>oops</html>", status = HttpStatusCode.OK, headers = headersOf("Content-Type", "text/html"))
        }
        val cache = FakeCache(index = staleHtml)
        val catalog = ModelsDevCatalog(HttpClient(engine), cache, now = { ModelsDevCatalog.TTL_MS + 1_000L })

        // Кривое тело с HTTP 200 — не «свежий пустой индекс», а сбой: stale жив.
        assertEquals(
            setOf("text"),
            catalog.fileSupportForEndpoint("https://api.vendor.example/v1", "doc-model")?.inputModalities,
        )
        assertEquals(0, cache.indexWrites)
    }

    @Test
    fun fileCache_indexRoundTrips() = runTest {
        val cache = FileModelsDevCache(tmp.root)
        val index = ModelsDevIndexSnapshot(
            updatedAtEpochMs = 7L,
            providerKeyByHost = mapOf("api.vendor.example" to "vendor"),
            supportByModelId = mapOf("doc-model" to ModelFileSupport(true, setOf("text"))),
            conflictedModelIds = setOf("clash"),
        )

        cache.writeIndex(index)
        val read = cache.readIndex()

        assertEquals(index, read)
    }

    @Test
    fun fileCache_readsLegacySnapshotWithoutSupportFields() = runTest {
        val cache = FileModelsDevCache(tmp.root)
        tmp.root.resolve("opencode.json")
            .writeText("""{"updatedAtEpochMs":5,"npmByModelId":{"m1":"@ai-sdk/anthropic"}}""")

        val read = cache.read("opencode")

        assertEquals(mapOf("m1" to "@ai-sdk/anthropic"), read?.npmByModelId)
        assertTrue(read?.attachmentByModelId.orEmpty().isEmpty())
        assertTrue(read?.modalitiesByModelId.orEmpty().isEmpty())
    }

    @Test
    fun fileCache_roundTrips() = runTest {
        val cache = FileModelsDevCache(tmp.root)
        val snapshot = ModelsDevSnapshot(
            updatedAtEpochMs = 42L,
            npmByModelId = mapOf("a" to "@ai-sdk/anthropic"),
            nameByModelId = mapOf("a" to "A"),
            attachmentByModelId = mapOf("a" to true),
            modalitiesByModelId = mapOf("a" to setOf("text", "video")),
        )

        cache.write("opencode", snapshot)
        val read = cache.read("opencode")

        assertEquals(snapshot, read)
    }

    @Test
    fun catalogKey_splitsZenAndGo() {
        assertEquals("opencode", catalogKey("https://opencode.ai/zen/v1"))
        assertEquals("opencode-go", catalogKey("https://opencode.ai/zen/go/v1"))
        assertEquals("opencode", catalogKey("https://opencode.ai/inference/v1"))
        assertEquals("opencode-go", catalogKey("https://opencode.ai/inference/go/v1"))
    }

    @Test
    fun namesFor_returnsLabels() = runBlocking {
        val engine = MockEngine {
            respond(fixture, status = HttpStatusCode.OK, headers = headersOf("Content-Type", "application/json"))
        }
        val catalog = ModelsDevCatalog(HttpClient(engine), FakeCache(), now = { 1_000_000L })

        val names = catalog.namesFor("opencode")

        assertEquals("GPT-5.5", names["gpt-5.5"])
        assertTrue(names.containsKey("claude-opus-4-8"))
    }
}
