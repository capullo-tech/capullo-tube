package tech.capullo.tubecapullo.agent.mcp

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The app's MCP endpoint for the agent: a loopback-only HTTP server that speaks just enough
 * Streamable HTTP for OpenCode's client (POST JSON-RPC answered as JSON; GET/DELETE 405). It
 * exists only while a turn runs — [open] before the guest starts, [close] after — and every
 * request must carry the one-time bearer token from [open], because any app on the phone can
 * reach a loopback port.
 */
@Singleton
class CapulloMcpServer @Inject constructor(private val tools: CapulloTools) {
    /** A running endpoint: the URL and token to put in the guest's `mcp` config. */
    class Lease(val port: Int, val token: String) {
        val url: String get() = "http://127.0.0.1:$port/mcp"
    }

    private val lock = Any()
    private var server: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var token: String? = null
    private var sessionId: String? = null

    /** Starts the endpoint (or returns the running one). Null when no loopback port could be bound. */
    fun open(): Lease? = synchronized(lock) {
        server?.let { return Lease(it.localPort, token!!) }
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
            }
        } catch (e: IOException) {
            Log.w(TAG, "mcp bind failed: ${e.message}")
            return null
        }
        val fresh = randomHex()
        val session = randomHex()
        val job = SupervisorJob()
        val own = CoroutineScope(job + Dispatchers.IO)
        server = socket
        scope = own
        token = fresh
        sessionId = session
        own.launch { accept(socket, own, fresh, session) }
        Log.i(TAG, "mcp listening port=${socket.localPort}")
        Lease(socket.localPort, fresh)
    }

    /** Stops the endpoint; in-flight tool calls are cancelled with the scope. */
    fun close() {
        val (socket, own) = synchronized(lock) {
            val s = server
            val c = scope
            server = null
            scope = null
            token = null
            sessionId = null
            s to c
        }
        runCatching { socket?.close() }
        own?.cancel()
        if (socket != null) Log.i(TAG, "mcp closed")
    }

    private suspend fun accept(socket: ServerSocket, own: CoroutineScope, bearer: String, session: String) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                return
            }
            own.launch { serve(client, bearer, session) }
        }
    }

    private suspend fun serve(client: Socket, bearer: String, session: String) {
        client.use { socket ->
            socket.soTimeout = READ_TIMEOUT_MS
            val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
            val requestLine = input.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
            val auth = headers["authorization"].orEmpty()
            if (auth != "Bearer $bearer") {
                write(socket, McpProtocol.unauthorized(), null)
                return
            }
            if (path != "/mcp") {
                write(socket, McpProtocol.Response(404), null)
                return
            }
            val response = when (method) {
                "GET", "DELETE" -> McpProtocol.methodNotAllowed()
                "POST" -> {
                    val length = headers["content-length"]?.toIntOrNull() ?: -1
                    if (length !in 0..MAX_BODY_BYTES) {
                        write(socket, McpProtocol.badRequest("Bad Content-Length"), null)
                        return
                    }
                    val body = CharArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(body, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read != length) {
                        write(socket, McpProtocol.badRequest("Truncated body"), null)
                        return
                    }
                    McpProtocol.handlePost(String(body), headers["mcp-session-id"], session, tools.tools)
                }

                else -> McpProtocol.methodNotAllowed()
            }
            Log.i(TAG, "mcp $method $path -> ${response.status}")
            write(socket, response, response.sessionId)
        }
    }

    private fun write(socket: Socket, response: McpProtocol.Response, sessionId: String?) {
        val body = response.body?.let { BODY_JSON.encodeToString(JsonObject.serializer(), it) }
        val head = buildString {
            append("HTTP/1.1 ${response.status} ${reason(response.status)}\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${body?.toByteArray(Charsets.UTF_8)?.size ?: 0}\r\n")
            append("Connection: close\r\n")
            if (sessionId != null) append("Mcp-Session-Id: $sessionId\r\n")
            append("\r\n")
        }
        val out = socket.getOutputStream()
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        body?.let { out.write(it.toByteArray(Charsets.UTF_8)) }
        out.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        else -> "Error"
    }

    private fun randomHex(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TAG = "TubeAgent"
        const val READ_TIMEOUT_MS = 120_000
        const val MAX_BODY_BYTES = 1 shl 20
        val BODY_JSON = kotlinx.serialization.json.Json { encodeDefaults = true }
    }
}
