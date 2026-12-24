package space.klsat.craft

import space.klsat.core.CaptureResult

/** A camera fixed to the body. [boresight] and [up] are unit body axes at a right angle; [fovDeg] covers the picture's height. */
data class CameraSpec(val boresight: Vec3, val up: Vec3, val fovDeg: Double, val widthPx: Int, val heightPx: Int)

/**
 * What the camera looks at when a picture is taken, in Earth-fixed axes (see [Frames]): x to latitude 0 and longitude 0,
 * z to the north pole. [look] and [up] are unit vectors.
 */
data class CameraView(
    val utcMs: Long, val positionKm: Vec3, val look: Vec3, val up: Vec3,
    val fovDeg: Double, val widthPx: Int, val heightPx: Int,
)

/** Makes the pictures of a simulated camera. */
fun interface PictureSource {
    /**
     * Start one picture and return at once. Call [callback] exactly once, from any thread, with the JPEG or a Failure.
     * [view] is null for a craft whose profile describes no camera.
     */
    fun take(view: CameraView?, callback: (CaptureResult) -> Unit)
}
