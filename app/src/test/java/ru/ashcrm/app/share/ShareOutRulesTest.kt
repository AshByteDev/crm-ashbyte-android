package ru.ashcrm.app.share

import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.ashcrm.app.net.json

/** «Поделиться» файлом из CRM (docs/ANDROID_CONTRACT.md §7.8). */
class ShareOutRulesTest {
    private val portal = "https://crm.example.ru"
    private val ext = mapOf("image/jpeg" to "jpg", "application/pdf" to "pdf")

    private fun msg(files: String) = json.decodeFromString<JsonObject>("""{"t": "share-out", "files": $files}""")
    private fun parse(files: String) = ShareOutRules.parse(msg(files), portal) { ext[it] }

    @Test fun `files of the media of the portal are taken with their name, type and size`() {
        val got = parse(
            """[{"url": "https://crm.example.ru/media/a1?s=x&e=9", "name": "Счёт.pdf", "type": "application/pdf", "size": 52311},
                {"url": "https://crm.example.ru/media/a2", "name": "Фото 2", "type": "image/jpeg", "size": 0}]""",
        )
        assertEquals(
            listOf(
                OutFile("https://crm.example.ru/media/a1?s=x&e=9", "Счёт.pdf", "application/pdf", 52311),
                OutFile("https://crm.example.ru/media/a2", "Фото 2.jpg", "image/jpeg", 0),
            ),
            got,
        )
    }

    @Test fun `another site, another path, another scheme and garbage are dropped`() {
        val got = parse(
            """[{"url": "https://evil.example.com/media/a1", "name": "x", "type": "image/jpeg"},
                {"url": "https://crm.example.ru/api/v1/me", "name": "x", "type": "image/jpeg"},
                {"url": "http://crm.example.ru/media/a1", "name": "x", "type": "image/jpeg"},
                {"url": "https://crm.example.ru.evil.com/media/a1", "name": "x", "type": "image/jpeg"},
                {"url": "https://crm.example.ru/media/../api/v1/me", "name": "x", "type": "image/jpeg"},
                {"url": 5}, "строка", {"name": "без адреса"},
                {"url": "https://crm.example.ru/media/ok", "name": "../../etc/passwd", "type": "text/html; x"}]""",
        )
        assertEquals(listOf(OutFile("https://crm.example.ru/media/ok", "passwd", "application/octet-stream", 0)), got)
    }

    @Test fun `no files, not an array — nothing`() {
        assertTrue(ShareOutRules.parse(json.decodeFromString("""{"t": "share-out"}"""), portal) { null }.isEmpty())
        assertTrue(parse("\"x\"").isEmpty())
    }

    @Test fun `at most ten files`() {
        val many = (1..12).joinToString(",", "[", "]") { """{"url": "$portal/media/f$it", "name": "f$it.pdf", "type": "application/pdf"}""" }
        assertEquals(10, parse(many).size)
    }

    @Test fun `a portal with a port and a local http address works too`() {
        val local = ShareOutRules.parse(msg("""[{"url": "http://192.168.1.5:8780/media/a1", "name": "a.pdf", "type": "application/pdf"}]"""), "http://192.168.1.5:8780") { null }
        assertEquals(1, local.size)
    }

    @Test fun `too big by the sizes the page knows`() {
        assertFalse(ShareOutRules.tooBig(listOf(OutFile("u", "a", "t", 150L shl 20), OutFile("u", "b", "t", 50L shl 20))))
        assertTrue(ShareOutRules.tooBig(listOf(OutFile("u", "a", "t", 150L shl 20), OutFile("u", "b", "t", 51L shl 20))))
    }

    @Test fun `the type of the share sheet`() {
        assertEquals("image/jpeg", ShareOutRules.chooserType(listOf("image/jpeg")))
        assertEquals("image/jpeg", ShareOutRules.chooserType(listOf("image/jpeg", "image/jpeg")))
        assertEquals("image/*", ShareOutRules.chooserType(listOf("image/jpeg", "image/png")))
        assertEquals("*/*", ShareOutRules.chooserType(listOf("image/jpeg", "application/pdf")))
    }

    @Test fun `the same name twice goes into its own folder`() {
        assertEquals(listOf("0/a.jpg", "1/a.jpg"), ShareOutRules.paths(listOf("a.jpg", "a.jpg")))
    }
}
