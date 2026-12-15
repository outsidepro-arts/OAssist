package ru.outsideproarts.oassist.core.agent

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.data.memory.MemoryStore
import ru.outsideproarts.oassist.core.data.skill.SkillStore
import ru.outsideproarts.oassist.core.model.SkillInfo
import ru.outsideproarts.oassist.core.model.ToolAccess
import ru.outsideproarts.oassist.core.model.ToolCategory
import ru.outsideproarts.oassist.core.model.ToolGroups

private class FakeMemory(var text: String = "") : MemoryStore {
    override suspend fun read(): String = text
    override suspend fun write(text: String) {
        this.text = text
    }

    override suspend fun append(line: String) {
        text = if (text.isEmpty()) line else "$text\n$line"
    }

    override suspend fun clear() {
        text = ""
    }
}

private class FakeSkills(val skills: MutableList<SkillInfo> = mutableListOf()) : SkillStore {
    override suspend fun list(): List<SkillInfo> = skills.toList()
    override suspend fun get(name: String): SkillInfo? = skills.find { it.name == name }
    override suspend fun upsert(name: String, title: String, body: String) {
        // Как FileSkillStore: запись не трогает флаг вкл/выкл.
        val enabled = skills.find { it.name == name }?.enabled ?: true
        skills.removeAll { it.name == name }
        skills.add(SkillInfo(name, title, body, enabled))
    }

    override suspend fun setEnabled(name: String, enabled: Boolean) {
        val i = skills.indexOfFirst { it.name == name }
        if (i >= 0) skills[i] = skills[i].copy(enabled = enabled)
    }

    override suspend fun delete(name: String) {
        skills.removeAll { it.name == name }
    }
}

class MemoryToolsTest {

    @Test
    fun get_empty_saysSo() = runTest {
        val out = MemoryGetTool(FakeMemory()).execute(buildJsonObject { })

        assertTrue(out.success)
        assertEquals("(память пуста)", out.output)
    }

    @Test
    fun put_appendAndReplace() = runTest {
        val memory = FakeMemory("a")

        val appended = MemoryPutTool(memory).execute(buildJsonObject { put("text", "b") })
        assertTrue(appended.success)
        assertEquals("a\nb", memory.text)

        val replaced = MemoryPutTool(memory).execute(buildJsonObject {
            put("text", "c")
            put("mode", "replace")
        })
        assertTrue(replaced.success)
        assertEquals("c", memory.text)
    }

    @Test
    fun put_invalidArgumentTypes_preserveMemory() = runTest {
        val invalidValues = listOf("null", "42", "true", "{}", "[]")
        for (value in invalidValues) {
            for (arguments in listOf(
                """{"text":$value,"mode":"replace"}""",
                """{"text":"new fact","mode":$value}""",
            )) {
                val memory = FakeMemory("existing fact")
                val result = MemoryPutTool(memory).execute(Json.parseToJsonElement(arguments) as kotlinx.serialization.json.JsonObject)

                assertEquals(arguments, false, result.success)
                assertEquals(arguments, "existing fact", MemoryGetTool(memory).execute(buildJsonObject { }).output)
            }
        }
    }

    @Test
    fun put_stringValuesKeepExistingSemantics() = runTest {
        val memory = FakeMemory("existing")
        val tool = MemoryPutTool(memory)
        for (mode in listOf("", "other", "append")) {
            assertTrue(tool.execute(buildJsonObject { put("text", " null "); put("mode", mode) }).success)
        }
        assertEquals("existing\nnull\nnull\nnull", memory.text)
    }

    @Test
    fun put_blankText_refuses() = runTest {
        val out = MemoryPutTool(FakeMemory()).execute(buildJsonObject { put("text", "  ") })

        assertEquals(false, out.success)
    }

    @Test
    fun forget_removesMatchingLines() = runTest {
        val memory = FakeMemory("любит чай\nзовут Иван\nлюбит кофе")

        val out = MemoryForgetTool(memory).execute(buildJsonObject { put("query", "чай") })

        assertTrue(out.success)
        assertEquals("зовут Иван\nлюбит кофе", memory.text)
    }

    @Test
    fun forget_noMatch_saysSo() = runTest {
        val out = MemoryForgetTool(FakeMemory("a")).execute(buildJsonObject { put("query", "zzz") })

        assertTrue(out.success)
        assertTrue(out.output.contains("zzz"))
    }

    @Test
    fun forget_blankQuery_refuses() = runTest {
        val out = MemoryForgetTool(FakeMemory("a")).execute(buildJsonObject { })

        assertEquals(false, out.success)
    }

    @Test
    fun groups_getRead_putForgetWrite() {
        val memory = FakeMemory()
        val readGroup = ToolGroups.key(ToolCategory.APP_DATA, ToolAccess.READ)
        val writeGroup = ToolGroups.key(ToolCategory.APP_DATA, ToolAccess.WRITE)
        assertEquals(readGroup, MemoryGetTool(memory).groupKey)
        assertEquals(writeGroup, MemoryPutTool(memory).groupKey)
        assertEquals(writeGroup, MemoryForgetTool(memory).groupKey)
    }
}

class SkillToolsTest {

    private fun store() = FakeSkills(
        mutableListOf(
            SkillInfo("tea", "Чай", "Заваривай чай."),
            SkillInfo("off", "Выкл", "тело", enabled = false),
        ),
    )

    @Test
    fun list_onlyEnabled() = runTest {
        val out = SkillListTool(store()).execute(buildJsonObject { })

        assertTrue(out.success)
        assertTrue(out.output.contains("tea — Чай"))
        assertTrue(!out.output.contains("off"))
    }

    @Test
    fun list_empty_saysSo() = runTest {
        val out = SkillListTool(FakeSkills()).execute(buildJsonObject { })

        assertTrue(out.output.contains("нет включённых"))
    }

    @Test
    fun get_returnsBody() = runTest {
        val out = SkillGetTool(store()).execute(buildJsonObject { put("name", "tea") })

        assertTrue(out.success)
        assertEquals("Заваривай чай.", out.output)
    }

    @Test
    fun get_unknownOrDisabled_refuses() = runTest {
        val store = store()
        assertEquals(false, SkillGetTool(store).execute(buildJsonObject { put("name", "nope") }).success)
        assertEquals(
            false,
            SkillGetTool(store).execute(buildJsonObject { put("name", "off") }).success,
        )
    }

    @Test
    fun create_writesFields() = runTest {
        val store = FakeSkills()

        val out = SkillCreateTool(store).execute(buildJsonObject {
            put("name", "report")
            put("title", "Отчёт")
            put("body", "Собери данные.")
        })

        assertTrue(out.success)
        assertEquals(listOf(SkillInfo("report", "Отчёт", "Собери данные.")), store.skills)
    }

    @Test
    fun create_existingName_refusesAndKeepsBody() = runTest {
        val store = store()

        val out = SkillCreateTool(store).execute(buildJsonObject {
            put("name", "tea")
            put("body", "Другое")
        })

        assertEquals(false, out.success)
        assertTrue(out.output.contains("skill_update"))
        assertEquals("Заваривай чай.", store.skills.single { it.name == "tea" }.body)
    }

    @Test
    fun create_badNameOrBlankBody_refuses() = runTest {
        val store = FakeSkills()
        assertEquals(
            false,
            SkillCreateTool(store).execute(buildJsonObject { put("name", "Отчёт"); put("body", "x") }).success,
        )
        assertEquals(
            false,
            SkillCreateTool(store).execute(buildJsonObject { put("name", "ok"); put("body", "  ") }).success,
        )
        assertEquals(
            false,
            SkillCreateTool(store).execute(buildJsonObject { put("body", "x") }).success,
        )
        assertTrue(store.skills.isEmpty())
    }

    @Test
    fun writeTools_invalidArgumentTypes_failAndPreserveStore() = runTest {
        for (value in listOf("null", "42", "true", "{}", "[]")) {
            for (arguments in listOf(
                """{"name":$value,"body":"x"}""",
                """{"name":"ok","title":$value,"body":"x"}""",
                """{"name":"ok","body":$value}""",
            )) {
                val args = Json.parseToJsonElement(arguments) as kotlinx.serialization.json.JsonObject

                val createStore = FakeSkills()
                assertEquals(arguments, false, SkillCreateTool(createStore).execute(args).success)
                assertEquals(arguments, true, createStore.skills.isEmpty())

                val updateStore = FakeSkills(mutableListOf(SkillInfo("ok", "Заголовок", "текст")))
                assertEquals(arguments, false, SkillUpdateTool(updateStore).execute(args).success)
                assertEquals(arguments, "текст", updateStore.skills.single().body)
            }
        }
    }

    @Test
    fun update_replacesBodyAndKeepsTitleAndEnabled() = runTest {
        val store = FakeSkills(mutableListOf(SkillInfo("off", "Выкл", "старый", enabled = false)))

        val out = SkillUpdateTool(store).execute(buildJsonObject {
            put("name", "off")
            put("body", "новый")
        })

        assertTrue(out.success)
        val skill = store.skills.single()
        assertEquals("новый", skill.body)
        assertEquals("Выкл", skill.title)
        assertEquals(false, skill.enabled)
    }

    @Test
    fun update_newTitle_replacesOld() = runTest {
        val store = FakeSkills(mutableListOf(SkillInfo("tea", "Чай", "старый")))

        val out = SkillUpdateTool(store).execute(buildJsonObject {
            put("name", "tea")
            put("title", "Чай церемония")
            put("body", "новый")
        })

        assertTrue(out.success)
        assertEquals("Чай церемония", store.skills.single().title)
    }

    @Test
    fun update_unknownName_refusesAndCreatesNothing() = runTest {
        val store = FakeSkills()

        val out = SkillUpdateTool(store).execute(buildJsonObject {
            put("name", "nope")
            put("body", "x")
        })

        assertEquals(false, out.success)
        assertTrue(out.output.contains("skill_create"))
        assertTrue(store.skills.isEmpty())
    }

    @Test
    fun writeGroups_createUpdateWrite_listGetRead() {
        val store = FakeSkills()
        val readGroup = ToolGroups.key(ToolCategory.APP_DATA, ToolAccess.READ)
        val writeGroup = ToolGroups.key(ToolCategory.APP_DATA, ToolAccess.WRITE)
        assertEquals(readGroup, SkillListTool(store).groupKey)
        assertEquals(readGroup, SkillGetTool(store).groupKey)
        assertEquals(writeGroup, SkillCreateTool(store).groupKey)
        assertEquals(writeGroup, SkillUpdateTool(store).groupKey)
    }

    @Test
    fun writeConfirmation_namesActionAndBody() {
        val arguments = buildJsonObject {
            put("name", "report")
            put("title", "Отчёт")
            put("body", "Собери данные.")
        }

        val create = SkillCreateTool(FakeSkills()).describeForConfirmation(arguments)
        assertTrue(create, create.startsWith("Создать навык «report»"))
        assertTrue(create, create.contains("«Отчёт»"))
        assertTrue(create, create.contains("Собери данные."))

        val update = SkillUpdateTool(FakeSkills()).describeForConfirmation(arguments)
        assertTrue(update, update.contains("Заменить текст навыка «report»"))
    }

    @Test
    fun writeConfirmation_longBody_marksTruncationAndFullLength() {
        val body = "ы".repeat(200)

        val out = SkillCreateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
            put("name", "report")
            put("body", body)
        })

        assertTrue(out, out.contains("… (всего 200 символов)"))
        assertTrue(out, !out.contains(body))
    }

    @Test
    fun writeConfirmation_truncationAgreesNumberWithWord() {
        listOf(
            81 to "81 символ",
            82 to "82 символа",
            105 to "105 символов",
            111 to "111 символов",
        ).forEach { (length, expected) ->
            val out = SkillCreateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
                put("name", "report")
                put("body", "ы".repeat(length))
            })
            assertTrue(out, out.contains("… (всего $expected)"))
        }
    }

    @Test
    fun writeConfirmation_createWithoutTitle_showsNameAsHeading() {
        val out = SkillCreateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
            put("name", "report")
            put("body", "текст")
        })

        assertTrue(out, out.contains("с заголовком «report»"))
    }

    @Test
    fun writeConfirmation_updateWithoutTitle_saysPreviousHeading() {
        val out = SkillUpdateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
            put("name", "report")
            put("body", "текст")
        })

        assertTrue(out, out.contains("с прежним заголовком"))
    }

    @Test
    fun writeConfirmation_hashSpaceLineIsNotAHeading() {
        // Правило store: строка «# » после trim — «#», заголовком не считается.
        val out = SkillUpdateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
            put("name", "report")
            put("title", "Заголовок из аргумента")
            put("body", "# \nтекст")
        })

        assertTrue(out, out.contains("«Заголовок из аргумента»"))
    }

    @Test
    fun writeConfirmation_bodyHeadingBeatsTitleArgument() {
        val out = SkillUpdateTool(FakeSkills()).describeForConfirmation(buildJsonObject {
            put("name", "report")
            put("title", "Игнорируется")
            put("body", "# Реальный заголовок\n\nтекст")
        })

        assertTrue(out, out.contains("«Реальный заголовок»"))
        assertTrue(out, !out.contains("Игнорируется"))
    }

    @Test
    fun writeConfirmation_malformedArguments_doNotThrow() {
        listOf(
            buildJsonObject { },
            buildJsonObject {
                put("name", 42)
                put("title", buildJsonObject { put("x", 1) })
                put("body", true)
            },
            buildJsonObject { put("body", buildJsonObject { }) },
        ).forEach { arguments ->
            val create = SkillCreateTool(FakeSkills()).describeForConfirmation(arguments)
            val update = SkillUpdateTool(FakeSkills()).describeForConfirmation(arguments)
            assertTrue(create, create.contains("навык"))
            assertTrue(update, update.contains("навык"))
        }
    }

    @Test
    fun writeResults_areDataNotOwnerInstructions() = runTest {
        val store = FakeSkills()
        val created = SkillCreateTool(store).execute(buildJsonObject {
            put("name", "report")
            put("body", "тело")
        })
        val updated = SkillUpdateTool(store).execute(buildJsonObject {
            put("name", "report")
            put("body", "новое тело")
        })

        assertTrue(created.success && updated.success)
        assertEquals(null, created.ownerInstructions)
        assertEquals(null, updated.ownerInstructions)
    }

    @Test
    fun create_nameBoundaryAndCase() = runTest {
        val store = FakeSkills()
        assertEquals(
            true,
            SkillCreateTool(store).execute(buildJsonObject { put("name", "a".repeat(64)); put("body", "x") }).success,
        )
        assertEquals(
            false,
            SkillCreateTool(store).execute(buildJsonObject { put("name", "a".repeat(65)); put("body", "x") }).success,
        )
        assertEquals(
            false,
            SkillCreateTool(store).execute(buildJsonObject { put("name", "Report"); put("body", "x") }).success,
        )
    }
}
