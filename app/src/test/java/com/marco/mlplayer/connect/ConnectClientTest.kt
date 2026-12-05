package com.marco.mlplayer.connect

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

class ConnectClientTest {
    @Test
    fun readsTheAnswerOfAPc() {
        val pc = ConnectClient.parsePc("""{"app":"sonara","id":"x","name":"Salotto","port":47812}""", "192.168.1.5")!!
        assertEquals(FoundPc("x", "Salotto", "192.168.1.5", 47812), pc)
        assertNull(ConnectClient.parsePc("""{"app":"altro","id":"x"}""", "h"))
        assertNull(ConnectClient.parsePc("non json", "h"))
    }

    /** Un finto PC che risponde una volta e riporta la richiesta ricevuta. */
    private fun server(status: Int, body: String, seen: StringBuilder): ServerSocket {
        val s = ServerSocket(0)
        thread {
            s.accept().use { c ->
                val input = c.getInputStream()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                val length = Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt()
                val data = ByteArray(length)
                var n = 0
                while (n < length) n += input.read(data, n, length - n)
                seen.append(head).append(String(data, Charsets.UTF_8))
                val bytes = body.toByteArray(Charsets.UTF_8)
                c.getOutputStream().write("HTTP/1.1 $status X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                c.getOutputStream().write(bytes)
                c.getOutputStream().flush()
            }
        }
        return s
    }

    @Test
    fun sendsTheTokenAndReadsAccentedText() {
        val seen = StringBuilder()
        server(200, """{"name":"Perché"}""", seen).use { s ->
            val r = ConnectClient.request("127.0.0.1", s.localPort, "POST", "/cmd", "abc", JSONObject().put("cmd", "già"))
            assertEquals("Perché", r.getString("name"))
        }
        assertTrue(seen.startsWith("POST /cmd HTTP/1.1"))
        assertTrue(seen.contains("Authorization: Bearer abc"))
        assertTrue(seen.contains("già"))
    }

    @Test
    fun errorsCarryTheMessageOfThePc() {
        server(403, """{"error":"Codice sbagliato"}""", StringBuilder()).use { s ->
            try {
                ConnectClient.request("127.0.0.1", s.localPort, "POST", "/pair", body = JSONObject())
                fail()
            } catch (e: ConnectException) {
                assertEquals(403, e.status)
                assertEquals("Codice sbagliato", e.message)
            }
        }
    }
}
