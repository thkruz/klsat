package space.klsat.craft

import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import space.klsat.core.CaptureResult
import space.klsat.core.FlightCore
import space.klsat.core.Json
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Pictures from a renderer: a program that draws the Earth. The camera's view goes to [url] as a JSON POST (README, "Pictures
 * of the Earth"); the answer is the JPEG. A renderer that is missing, slow or wrong is a failed capture, never a stand-in.
 * Throws IllegalArgumentException when [url] is not an http address.
 */
class RenderedPictures(url: String) : PictureSource {
    private val address = url.toHttpUrl()
    private val http = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()

    companion object {
        /** Under the core's own limit, so that the log names the renderer. */
        const val TIMEOUT_MS = FlightCore.CAPTURE_TIMEOUT_MS - 1000
        const val MAX_BYTES = 4_000_000
        private val JSON = "application/json".toMediaType()

        fun body(v: CameraView): String {
            fun list(p: Vec3) = listOf(p.x, p.y, p.z)
            return Json.write(linkedMapOf("utcMs" to v.utcMs, "positionKm" to list(v.positionKm), "look" to list(v.look), "up" to list(v.up),
                "fovDeg" to v.fovDeg, "width" to v.widthPx, "height" to v.heightPx))
        }

        fun result(status: Int, body: ByteArray): CaptureResult = when {
            status != 200 -> CaptureResult.Failure("renderer answered $status: ${String(body.copyOf(minOf(body.size, 200)))}")
            body.size > MAX_BYTES -> CaptureResult.Failure("the renderer's picture is larger than $MAX_BYTES bytes")
            body.size < 4 || body[0] != 0xFF.toByte() || body[1] != 0xD8.toByte() -> CaptureResult.Failure("renderer did not send a JPEG")
            else -> CaptureResult.Success(body)
        }
    }

    override fun take(view: CameraView?, callback: (CaptureResult) -> Unit) {
        if (view == null) return callback(CaptureResult.Failure("the craft profile has no camera block"))
        http.newCall(Request.Builder().url(address).post(body(view).toRequestBody(JSON)).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = callback(CaptureResult.Failure("renderer: $e"))
            override fun onResponse(call: Call, response: Response) = callback(
                try {
                    response.use { r ->
                        // One byte over the limit is enough to refuse it without reading the rest.
                        val source = r.body!!.source(); source.request(MAX_BYTES + 1L)
                        result(r.code, source.buffer.readByteArray(minOf(source.buffer.size, MAX_BYTES + 1L)))
                    }
                } catch (e: IOException) { CaptureResult.Failure("renderer: $e") },
            )
        })
    }
}
