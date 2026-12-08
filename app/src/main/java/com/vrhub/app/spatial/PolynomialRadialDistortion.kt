package com.vrhub.app.spatial

import kotlin.math.abs

/**
 * Radial lens distortion p' = p (1 + K1 r^2 + K2 r^4 + ...), with r in tan-angle units: distance
 * on the screen divided by the distance from the eye to the screen.
 *
 * Ported from the Cardboard SDK (sdk/polynomial_radial_distortion.cc, Apache License 2.0) via the
 * CardboardXR Unity reference project's PolynomialRadialDistortion.cs — see LICENSE.
 */
class PolynomialRadialDistortion(private val coefficients: FloatArray) {

    private fun distortionFactor(radiusSquared: Float): Float {
        var radiusFactor = 1f
        var distortionFactor = 1f
        for (coefficient in coefficients) {
            radiusFactor *= radiusSquared
            distortionFactor += coefficient * radiusFactor
        }
        return distortionFactor
    }

    fun distortRadius(radius: Float): Float = radius * distortionFactor(radius * radius)

    fun distort(x: Float, y: Float): FloatArray {
        val factor = distortionFactor(x * x + y * y)
        return floatArrayOf(x * factor, y * factor)
    }

    /** Solves distort(result) = (x, y) for the radius with the secant method, like the SDK. */
    fun distortInverse(x: Float, y: Float): FloatArray {
        val radius = kotlin.math.sqrt(x * x + y * y)
        if (radius < 1e-6f) return floatArrayOf(0f, 0f)

        var r0 = radius / 2f
        var r1 = radius / 3f
        var dr0 = radius - distortRadius(r0)
        var i = 0
        while (i < MAX_INVERSE_ITERATIONS && abs(r1 - r0) > 0.0001f) {
            val dr1 = radius - distortRadius(r1)
            val r2 = r1 - dr1 * ((r1 - r0) / (dr1 - dr0))
            r0 = r1
            r1 = r2
            dr0 = dr1
            i++
        }

        val scale = r1 / radius
        return floatArrayOf(x * scale, y * scale)
    }

    companion object {
        private const val MAX_INVERSE_ITERATIONS = 100
    }
}
