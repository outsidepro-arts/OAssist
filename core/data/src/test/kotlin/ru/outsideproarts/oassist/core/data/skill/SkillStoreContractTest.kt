package ru.outsideproarts.oassist.core.data.skill

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Контракт [FileSkillStore], на который опираются тулы skill_create/skill_update:
 * нормализация заголовка/тела при записи и различение «нет» и «нечитаем» в get().
 */
class SkillStoreContractTest {
    @get:Rule val temp = TemporaryFolder()

    private class Config : DataStore<Preferences> {
        override val data = MutableStateFlow<Preferences>(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            data.value = next
            return next
        }
    }

    @Test fun upsert_normalizesHeadingAndBody() = runBlocking {
        val dir = temp.newFolder()
        val skills = FileSkillStore({ dir }, Config())

        skills.upsert("plain", "Заголовок", "  текст  ")
        assertEquals("# Заголовок\n\nтекст", skills.get("plain")!!.body)
        assertEquals("Заголовок", skills.get("plain")!!.title)

        // Строка «# ...» в теле побеждает аргумент заголовка — как описано в skill_update.
        skills.upsert("plain", "Игнорируется", "# Реальный\n\nтекст")
        assertEquals("# Реальный\n\nтекст", skills.get("plain")!!.body)
        assertEquals("Реальный", skills.get("plain")!!.title)

        skills.upsert("plain", "  ", "без заголовка")
        assertEquals("# plain\n\nбез заголовка", skills.get("plain")!!.body)

        // Строка «# » после trim — «#» и заголовком не считается: то же правило,
        // по которому сводка подтверждения выбирает заголовок.
        skills.upsert("plain", "Т", "# \nтекст")
        assertEquals("# Т\n\n# \nтекст", skills.get("plain")!!.body)
        assertEquals("Т", skills.get("plain")!!.title)
    }

    @Test fun get_missingIsNullButUnreadableThrowsAndListSkips() = runBlocking {
        val dir = temp.newFolder()
        val skills = FileSkillStore({ dir }, Config())
        assertNull(skills.get("nope"))
        skills.upsert("broken", "Битый", "содержимое")
        skills.upsert("good", "Хороший", "содержимое")
        // Папка на месте файла: навык есть, но прочитать его нельзя.
        val file = File(dir, "skills/broken/SKILL.md")
        assertTrue(file.delete())
        assertTrue(file.mkdir())

        assertThrows(IOException::class.java) { runBlocking { skills.get("broken") } }
        assertEquals(listOf("good"), skills.list().map { it.name })
    }
}
