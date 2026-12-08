package com.vrhub.app.spatial

/**
 * Physical description of the original 2014 Google Cardboard (v1) viewer.
 *
 * Values decoded from the Cardboard SDK's qrcode/cardboard_v1/cardboard_v1.cc, matched against
 * sdk/cardboard_device.proto's DeviceParams. Lengths are in meters, angles in degrees. Ported via
 * the CardboardXR Unity reference project's ViewerParams.cs (Apache License 2.0 — see LICENSE).
 */
object CardboardViewerParams {
    const val SCREEN_TO_LENS_DISTANCE = 0.042f
    const val INTER_LENS_DISTANCE = 0.06f

    // Left eye's view extent (left, right, bottom, top) from the optical axis, in degrees.
    // The right eye mirrors left and right.
    val LEFT_EYE_FOV_ANGLES = floatArrayOf(40f, 40f, 40f, 40f)

    // K1, K2 of p' = p (1 + K1 r^2 + K2 r^4), r in tan-angle units.
    val DISTORTION_COEFFICIENTS = floatArrayOf(0.441f, 0.156f)
}
