package tether.messaging

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tether.cli.McpServer
import tether.cli.McpTool
import tether.cli.ToolOutput
import tether.cli.parseJsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Executors

class ChatToolServerTest {
    private val echo = object : McpTool {
        override val name = "echo"
        override val description = "Echoes"
        override val inputSchema = buildJsonObject { put("type", "object") }
        override fun call(args: JsonObject) = ToolOutput("ok")
    }
    private val executor = Executors.newCachedThreadPool()
    private val server = ChatToolServer(executor)
    private val endpoint = server.register(McpServer("tether", listOf(echo)))
    private val http = HttpClient.newHttpClient()

    @After fun stop() {
        server.dispose()
        executor.shutdownNow()
    }

    private fun post(body: String, token: String? = endpoint.token): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI(endpoint.url)).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
        token?.let { request.header("Authorization", "Bearer $it") }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test fun listensOnLoopbackOnly() {
        assertTrue(endpoint.url, endpoint.url.startsWith("http://127.0.0.1:") && endpoint.url.endsWith("/mcp"))
    }

    @Test fun aToolCallRoundTrips() {
        val response = post("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"echo","arguments":{}}}""")
        assertEquals(200, response.statusCode())
        assertTrue(response.headers().firstValue("Content-Type").get().startsWith("application/json"))
        assertTrue(response.body(), parseJsonObject(response.body())!!.toString().contains("\"ok\""))
    }

    @Test fun aNotificationIsAccepted() {
        assertEquals(202, post("""{"jsonrpc":"2.0","method":"notifications/initialized"}""").statusCode())
    }

    @Test fun aMissingOrWrongTokenIsRefused() {
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = null).statusCode())
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""", token = "nope").statusCode())
    }

    @Test fun anUnregisteredTokenIsRefused() {
        server.unregister(endpoint)
        assertEquals(401, post("""{"jsonrpc":"2.0","id":1,"method":"ping"}""").statusCode())
    }

    @Test fun getIsNotOffered() {
        val request = HttpRequest.newBuilder(URI(endpoint.url)).GET().header("Authorization", "Bearer ${endpoint.token}").build()
        assertEquals(405, http.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
    }

    @Test fun tokensAreLongAndDistinct() {
        val other = server.register(McpServer("tether", listOf(echo)))
        assertTrue(endpoint.token != other.token && endpoint.token.length >= 43)
    }
}
