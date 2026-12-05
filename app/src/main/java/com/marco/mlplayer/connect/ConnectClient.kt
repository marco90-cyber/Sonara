package com.marco.mlplayer.connect

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/** Un PC con Sonara trovato sulla rete di casa. */
data class FoundPc(val id: String, val name: String, val host: String, val port: Int)

/** Una risposta di errore del PC (o il PC non raggiungibile, con [status] 0). */
class ConnectException(val status: Int, message: String) : IOException(message)

/**
 * Il collegamento di rete con Sonara per Windows: ricerca (UDP) e richieste HTTP.
 * L'HTTP passa da un Socket semplice, solo verso il PC scelto: così il resto dell'app continua a non accettare traffico in chiaro.
 */
object ConnectClient {
    const val DISCOVERY_PORT = 47810
    const val DEFAULT_PORT = 47811
    private const val HELLO = "SONARA?"
    private const val MAX_ANSWER = 40 * 1024 * 1024

    /** Cerca i PC per [millis] millisecondi. Bloccante. */
    fun discover(millis: Int = 2000, port: Int = DISCOVERY_PORT, extra: List<String> = emptyList()): List<FoundPc> {
        val found = LinkedHashMap<String, FoundPc>()
        DatagramSocket().use { s ->
            s.broadcast = true
            s.soTimeout = 200
            val targets = LinkedHashSet<String>()
            targets.add("255.255.255.255")
            runCatching {
                for (n in NetworkInterface.getNetworkInterfaces()) {
                    if (!n.isUp || n.isLoopback) continue
                    n.interfaceAddresses.mapNotNullTo(targets) { it.broadcast?.hostAddress }
                }
            }
            targets.addAll(extra)
            val hello = HELLO.toByteArray()
            fun ask() = targets.forEach { t -> runCatching { s.send(DatagramPacket(hello, hello.size, InetAddress.getByName(t), port)) } }
            val start = System.currentTimeMillis()
            var again = false
            ask()
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() - start < millis) {
                // un pacchetto può perdersi: a metà si richiede
                if (!again && System.currentTimeMillis() - start > millis / 2) { again = true; ask() }
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: SocketTimeoutException) { continue }
                val host = p.address.hostAddress ?: continue
                parsePc(String(p.data, 0, p.length, Charsets.UTF_8), host)?.let { found[it.id] = it }
            }
        }
        return found.values.toList()
    }

    fun parsePc(json: String, host: String): FoundPc? = runCatching {
        val o = JSONObject(json)
        if (o.optString("app") != "sonara") return null
        val id = o.optString("id")
        if (id.isBlank()) null else FoundPc(id, o.optString("name", "PC"), host, o.optInt("port", DEFAULT_PORT))
    }.getOrNull()

    /** Il PC che risponde a questo indirizzo («192.168.1.10» o «192.168.1.10:47812»). Bloccante. */
    fun probe(address: String): FoundPc {
        val a = address.trim().removePrefix("http://").trimEnd('/')
        val host = a.substringBefore(':')
        val port = a.substringAfter(':', "").toIntOrNull() ?: DEFAULT_PORT
        val o = request(host, port, "GET", "/ping", timeoutMs = 4000)
        return parsePc(o.toString(), host) ?: throw ConnectException(0, "A questo indirizzo non risponde Sonara")
    }

    /** Una richiesta al PC; il corpo della risposta, o [ConnectException]. Bloccante. */
    fun request(
        host: String, port: Int, method: String, path: String,
        token: String? = null, body: JSONObject? = null, timeoutMs: Int = 6000,
    ): JSONObject {
        val status: Int
        val text: String
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), minOf(timeoutMs, 4000))
                s.soTimeout = timeoutMs
                val data = body?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                val head = StringBuilder("$method $path HTTP/1.1\r\nHost: $host:$port\r\nContent-Length: ${data.size}\r\nConnection: close\r\n")
                if (body != null) head.append("Content-Type: application/json\r\n")
                if (token != null) head.append("Authorization: Bearer $token\r\n")
                head.append("\r\n")
                val out = s.getOutputStream()
                out.write(head.toString().toByteArray(Charsets.US_ASCII))
                out.write(data)
                out.flush()
                val r = readAnswer(s.getInputStream())
                status = r.first
                text = r.second
            }
        } catch (e: ConnectException) {
            throw e
        } catch (e: IOException) {
            throw ConnectException(0, "Il PC non risponde: controlla che Sonara sia aperta e che il telefono sia sullo stesso Wi-Fi")
        }
        val o = runCatching { JSONObject(text) }.getOrNull() ?: throw ConnectException(status, "Risposta non valida dal PC")
        if (status != 200) throw ConnectException(status, o.optString("error").ifBlank { "Errore $status dal PC" })
        return o
    }

    private fun readAnswer(input: InputStream): Pair<Int, String> {
        val i = input.buffered()
        fun line(): String {
            val b = ByteArrayOutputStream()
            while (true) {
                val c = i.read()
                if (c < 0) throw IOException("risposta interrotta")
                if (c == '\n'.code) break
                if (c != '\r'.code) b.write(c)
                if (b.size() > 8192) throw IOException("risposta non valida")
            }
            return b.toString("US-ASCII")
        }
        val status = line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("risposta non valida")
        var length = -1
        while (true) {
            val l = line()
            if (l.isEmpty()) break
            if (l.startsWith("Content-Length:", ignoreCase = true)) length = l.substringAfter(':').trim().toIntOrNull() ?: -1
        }
        if (length < 0 || length > MAX_ANSWER) throw IOException("risposta non valida")
        val data = ByteArray(length)
        var n = 0
        while (n < length) {
            val r = i.read(data, n, length - n)
            if (r < 0) throw IOException("risposta interrotta")
            n += r
        }
        return status to String(data, Charsets.UTF_8)
    }
}
