package tether.messaging

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.concurrency.AppExecutorUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tether.cli.McpEndpoint
import tether.cli.McpServer
import tether.cli.parseJsonObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * Serves MCP servers to ACP agents over Streamable HTTP, answering each POST with plain JSON (no SSE). It listens on the
 * loopback address only, on a port picked when the first server is registered. Each registered server has its own
 * random bearer token, which is how a request finds its chat and how other local processes are kept out.
 *
 * @param executor runs the request handlers; defaults to the application's pool.
 */
@Service(Service.Level.APP)
class ChatToolServer(private val executor: Executor = AppExecutorUtil.getAppExecutorService()) : Disposable {
    private val servers = ConcurrentHashMap<String, McpServer>()
    private val random = SecureRandom()
    @Volatile private var http: HttpServer? = null

    /** Serves [server] under a new token; starts listening on first use. */
    fun register(server: McpServer): McpEndpoint {
        val token = newToken()
        servers[token] = server
        return McpEndpoint("http://127.0.0.1:${listening().address.port}$PATH", token)
    }

    /** Stops serving [endpoint]'s server; its token is refused from now on. */
    fun unregister(endpoint: McpEndpoint) {
        servers.remove(endpoint.token)
    }

    @Synchronized
    private fun listening(): HttpServer = http ?: HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also {
        it.createContext(PATH, ::handle)
        it.executor = executor
        it.start()
        http = it
    }

    private fun newToken(): String =
        ByteArray(TOKEN_BYTES).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    /** Answers one request: 401 without a known token, 405 for anything but POST, 400 for bad JSON, 202 for a notification, else the reply. */
    private fun handle(exchange: HttpExchange) {
        exchange.use {
            val token = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")?.trim()
            val server = token?.let(servers::get) ?: return respond(exchange, 401)
            if (exchange.requestMethod != "POST") return respond(exchange, 405)
            val message = parseJsonObject(exchange.requestBody.readBytes().decodeToString()) ?: return respond(exchange, 400)
            if (!server.isRequest(message)) return respond(exchange, 202)
            val body = server.reply(message).toString().encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    private fun respond(exchange: HttpExchange, status: Int) = exchange.sendResponseHeaders(status, -1)

    override fun dispose() {
        http?.stop(0)
        servers.clear()
    }

    companion object {
        private const val PATH = "/mcp"
        private const val TOKEN_BYTES = 32

        fun getInstance(): ChatToolServer = service()
    }
}
