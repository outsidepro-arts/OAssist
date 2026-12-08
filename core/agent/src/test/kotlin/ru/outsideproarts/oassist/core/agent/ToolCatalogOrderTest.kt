package ru.outsideproarts.oassist.core.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Порядок массива tools входит в prompt cache-префикс запроса: между ходами он
 * обязан совпадать, включая внешние (MCP) инструменты, каталог которых сервер
 * может вернуть в произвольной последовательности.
 */
class ToolCatalogOrderTest {

    private fun tool(name: String): Tool = object : Tool {
        override val schema = ToolSchema(name, "описание $name", buildJsonObject { put("type", "object") })
        override suspend fun execute(arguments: JsonObject): ToolResult = ToolResult(true, "ok")
    }

    @Test
    fun stableExternalOrder_sortsByNameRegardlessOfServerResponseOrder() {
        val fromServers = listOf(tool("mcp_b_read"), tool("mcp_a_write"), tool("mcp_a_read"))

        assertEquals(
            listOf("mcp_a_read", "mcp_a_write", "mcp_b_read"),
            ToolCatalog.stableExternalOrder(fromServers).map { it.schema.name },
        )
    }
}
