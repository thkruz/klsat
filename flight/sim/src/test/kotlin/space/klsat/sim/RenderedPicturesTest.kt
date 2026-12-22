package space.klsat.sim

import com.sun.net.httpserver.HttpServer
import space.klsat.core.CaptureResult
import space.klsat.core.Json
import space.klsat.craft.CameraView
import space.klsat.craft.Vec3
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RenderedPicturesTest {
    private val view = CameraView(1_797_638_400_000, Vec3(6900.0, 0.0, 0.0), Vec3(-1.0, 0.0, 0.0), Vec3(0.0, 0.0, 1.0), 37.0, 1280, 720)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

    private fun take(url: String, v: CameraView? = view): CaptureResult =
        CompletableFuture<CaptureResult>().also { f -> RenderedPictures(url).take(v) { f.complete(it) } }.get(10, TimeUnit.SECONDS)

    /** One renderer that answers with [status] and [answer]; returns the capture result and the request it received. */
    private fun with(status: Int, answer: ByteArray): Pair<CaptureResult, String> {
        var body = ""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x -> body = String(x.requestBody.readBytes()); x.sendResponseHeaders(status, answer.size.toLong()); x.responseBody.use { it.write(answer) } }
        server.start()
        try { return take("http://127.0.0.1:${server.address.port}/capture") to body } finally { server.stop(0) }
    }

    @Test fun sendsTheViewAndKeepsTheJpeg() {
        val (result, body) = with(200, jpeg)
        assertContentEquals(jpeg, assertIs<CaptureResult.Success>(result).jpeg)
        val sent = Json.parse(body) as Map<*, *>
        assertEquals(setOf("utcMs", "positionKm", "look", "up", "fovDeg", "width", "height"), sent.keys)
        assertEquals(listOf(6900.0, 0.0, 0.0), (sent["positionKm"] as List<*>).map { (it as Number).toDouble() })
        assertEquals(1280, (sent["width"] as Number).toInt())
    }

    @Test fun aRendererThatFailsIsAFailedCapture() {
        assertTrue("500" in assertIs<CaptureResult.Failure>(with(500, "no".toByteArray()).first).message)
        assertIs<CaptureResult.Failure>(with(200, "not a picture".toByteArray()).first)
        assertIs<CaptureResult.Failure>(take("http://127.0.0.1:1/capture"))
        assertIs<CaptureResult.Failure>(take("http://127.0.0.1:1/capture", null))
    }
}
