package ru.outsideproarts.oassist.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import ru.outsideproarts.oassist.core.data.skill.SkillStore
import ru.outsideproarts.oassist.core.model.SkillInfo

/**
 * Навыки агента: чтение — свободно (в системном промпте только каталог,
 * `skill_get` подтягивает полное тело по имени). Создание и правка —
 * `skill_create`/`skill_update`, запись идёт через общий approval gate
 * (группа APP_DATA.WRITE, как запись в память). Вкл/выкл и удаление —
 * только из настроек, не тулами.
 */
class SkillListTool(private val skills: SkillStore) : Tool {
    override val schema = ToolSchema(
        name = "skill_list",
        description = "Список включённых навыков (имя — краткое описание). " +
            "Каталог содержит только сведения для выбора. Перед выполнением процедуры прочитай полный навык через skill_get.",
        parameters = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { })
        },
    )

    override suspend fun execute(arguments: JsonObject): ToolResult {
        val enabled = skills.list().filter { it.enabled }
        if (enabled.isEmpty()) return ToolResult(true, "(нет включённых навыков)")
        return ToolResult(true, enabled.joinToString("\n") { "${it.name} — ${it.title}" })
    }
}

class SkillGetTool(private val skills: SkillStore) : Tool {
    override val schema = ToolSchema(
        name = "skill_get",
        description = "Прочитать полное тело включённого навыка по имени. Успешное чтение необходимо перед выполнением его процедуры.",
        parameters = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "Имя навыка из каталога или skill_list")
                })
            })
            put("required", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("name")) })
        },
    )

    override suspend fun execute(arguments: JsonObject): ToolResult {
        val name = runCatching { arguments["name"]?.jsonPrimitive?.content }
            .getOrNull()?.trim().orEmpty()
        if (name.isEmpty()) return ToolResult(false, "Не указано имя навыка")
        val skill = skills.get(name)
            ?: return ToolResult(false, "Навык «$name» не найден")
        if (!skill.enabled) return ToolResult(false, "Навык «$name» выключен в настройках")
        return ToolResult(true, skill.body, ownerInstructions = skill.body)
    }
}

/** Итог разбора аргументов записи навыка (skill_create/skill_update). */
private sealed interface SkillWriteInput {
    data class Valid(val name: String, val title: String?, val body: String) : SkillWriteInput
    data class Invalid(val result: ToolResult) : SkillWriteInput
}

private fun skillWriteInput(arguments: JsonObject): SkillWriteInput {
    for (key in listOf("name", "title", "body")) {
        val value = arguments[key] ?: continue
        if (value !is JsonPrimitive || !value.isString) {
            return SkillWriteInput.Invalid(ToolResult(false, "$key должен быть строкой"))
        }
    }
    val name = (arguments["name"] as? JsonPrimitive)?.content.orEmpty().trim()
    if (name.isEmpty()) return SkillWriteInput.Invalid(ToolResult(false, "Не указано имя навыка"))
    if (!SkillInfo.NAME_PATTERN.matches(name)) {
        return SkillWriteInput.Invalid(
            ToolResult(
                false,
                "Некорректное имя навыка «$name»: строчные латинские буквы, цифры, «-» и «_», до 64 символов",
            ),
        )
    }
    val body = (arguments["body"] as? JsonPrimitive)?.content.orEmpty().trim()
    if (body.isEmpty()) {
        return SkillWriteInput.Invalid(ToolResult(false, "Пустой текст навыка — нечего сохранять"))
    }
    val title = (arguments["title"] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotEmpty() }
    return SkillWriteInput.Valid(name, title, body)
}

private class SkillConfirmation(val name: String, val title: String?, val preview: String)

/**
 * Разбор для диалога подтверждения: терпим к мусорным аргументам, секретов в них нет.
 * Заголовок показываем по правилу store: строка «# ...» в теле побеждает аргумент
 * title, иначе сводка подтверждала бы заголовок, который не сохранится.
 */
private fun skillConfirmation(arguments: JsonObject): SkillConfirmation {
    fun arg(key: String): String? =
        runCatching { arguments[key]?.jsonPrimitive?.content }.getOrNull()?.trim()
    val body = arg("body").orEmpty()
    val name = arg("name").orEmpty().ifEmpty { "?" }
    val headingLine = body.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("# ") }
    val title = if (headingLine != null) {
        // Как в FileSkillStore.readSkill: пустой заголовок означает имя навыка.
        headingLine.removePrefix("# ").trim().ifEmpty { name }
    } else {
        arg("title")?.takeIf { it.isNotEmpty() }
    }
    return SkillConfirmation(name = name, title = title, preview = skillPreview(body))
}

/**
 * Превью тела с явным признаком усечения и полным объёмом: сводка озвучивается
 * нарратором, и пользователь должен знать, что текст длиннее показанного.
 */
private fun skillPreview(body: String): String {
    val flat = body.trim().replace('\n', ' ')
    return if (flat.length <= SKILL_PREVIEW_LIMIT) {
        flat
    } else {
        flat.take(SKILL_PREVIEW_LIMIT) + "… (всего ${symbolCount(flat.length)})"
    }
}

/** Русское согласование числа и «символ»: 1 символ, 2 символа, 5 символов. */
private fun symbolCount(count: Int): String {
    val word = when {
        count % 100 in 11..14 -> "символов"
        count % 10 == 1 -> "символ"
        count % 10 in 2..4 -> "символа"
        else -> "символов"
    }
    return "$count $word"
}

private const val SKILL_PREVIEW_LIMIT = 80

class SkillCreateTool(private val skills: SkillStore) : Tool {
    override val schema = ToolSchema(
        name = "skill_create",
        description = "Создать новый навык — именованную процедуру для будущих задач по просьбе владельца. " +
            "Имя: строчные латинские буквы, цифры, «-» и «_». Если навык с таким именем уже есть, используй skill_update. " +
            "Включение и выключение навыка остаётся в настройках.",
        parameters = skillWriteParameters(),
    )

    override fun describeForConfirmation(arguments: JsonObject): String {
        val skill = skillConfirmation(arguments)
        // Без явного заголовка store пишет заголовком имени навыка.
        val title = skill.title ?: skill.name
        return "Создать навык «${skill.name}» с заголовком «$title»: ${skill.preview}"
    }

    override suspend fun execute(arguments: JsonObject): ToolResult {
        val input = when (val parsed = skillWriteInput(arguments)) {
            is SkillWriteInput.Invalid -> return parsed.result
            is SkillWriteInput.Valid -> parsed
        }
        if (skills.get(input.name) != null) {
            return ToolResult(
                false,
                "Навык «${input.name}» уже существует. Для изменения текста используй skill_update.",
            )
        }
        skills.upsert(input.name, input.title.orEmpty(), input.body)
        return ToolResult(true, "Навык «${input.name}» создан")
    }
}

class SkillUpdateTool(private val skills: SkillStore) : Tool {
    override val schema = ToolSchema(
        name = "skill_update",
        description = "Полностью заменить текст существующего навыка, включая созданный в настройках. " +
            "Имя навыка не меняется; если навыка нет, используй skill_create. " +
            "Включение и выключение навыка остаётся в настройках.",
        parameters = skillWriteParameters(),
    )

    override fun describeForConfirmation(arguments: JsonObject): String {
        val skill = skillConfirmation(arguments)
        // Без заголовка в теле и аргументе store сохраняет прежним fallback-заголовок
        // и дописывает его строкой «# ...» — прежнее значение сводке неизвестно.
        val titlePart = skill.title?.let { " с заголовком «$it»" } ?: " с прежним заголовком"
        return "Заменить текст навыка «${skill.name}»$titlePart: ${skill.preview}"
    }

    override suspend fun execute(arguments: JsonObject): ToolResult {
        val input = when (val parsed = skillWriteInput(arguments)) {
            is SkillWriteInput.Invalid -> return parsed.result
            is SkillWriteInput.Valid -> parsed
        }
        val existing = skills.get(input.name)
            ?: return ToolResult(
                false,
                "Навык «${input.name}» не найден. Для создания используй skill_create.",
            )
        // Заголовок без явного аргумента сохраняется прежним: upsert берёт его
        // как fallback-заголовок, когда в теле нет строки «# ...».
        skills.upsert(input.name, input.title ?: existing.title, input.body)
        return ToolResult(true, "Навык «${input.name}» обновлён")
    }
}

private fun skillWriteParameters(): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", buildJsonObject {
        put("name", buildJsonObject {
            put("type", "string")
            put("description", "Имя навыка: строчные латинские буквы, цифры, «-», «_», до 64 символов")
        })
        put("title", buildJsonObject {
            put("type", "string")
            put("description", "Заголовок; если тело уже содержит строку «# ...», действует она")
        })
        put("body", buildJsonObject {
            put("type", "string")
            put("description", "Полный текст навыка (Markdown)")
        })
    })
    put("required", buildJsonArray {
        add(JsonPrimitive("name"))
        add(JsonPrimitive("body"))
    })
}
