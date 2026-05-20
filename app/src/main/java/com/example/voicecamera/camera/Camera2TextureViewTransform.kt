package com.example.voicecamera.camera

import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import android.util.Size
import android.view.Display
import android.view.Surface
import android.view.TextureView
import kotlin.math.max
import kotlin.math.min

/**
 * Camera2 [TextureView] transform per Google's
 * [camera2-preview codelab](https://developer.android.com/codelabs/android-camera2-preview):
 *
 * **TextureView already compensates for sensor orientation.** Do not apply sensor/preview
 * rotation again (that double-rotates ~90° on phones). Only undo the view's default stretch,
 * FIT_CENTER scale, and rotate for **display** rotation (`-display°`).
 *
 * [previewRotationDegrees] is for [android.media.MediaRecorder.setOrientationHint] only.
 */
object Camera2TextureViewTransform {

    private const val TAG = "Cam2PreviewTransform"

    fun apply(
        textureView: TextureView,
        bufferSize: Size,
        sensorOrientation: Int,
        lensFacing: Int,
        display: Display,
        fitCenter: Boolean = true,
    ) {
        val viewWidth = textureView.width
        val viewHeight = textureView.height
        if (viewWidth <= 0 || viewHeight <= 0) return

        textureView.pivotX = 0f
        textureView.pivotY = 0f
        textureView.scaleX = 1f
        textureView.scaleY = 1f
        textureView.translationX = 0f
        textureView.translationY = 0f

        val displayRotationDeg = surfaceRotationToDegrees(display.rotation)
        val encodeHintDeg = previewRotationDegrees(sensorOrientation, displayRotationDeg, lensFacing)
        val relativeRotationDeg =
            computeRelativeRotation(sensorOrientation, displayRotationDeg, lensFacing)
        val rotationRequired = relativeRotationDeg % 180 != 0

        val previewW = bufferSize.width
        val previewH = bufferSize.height

        var scaleX = 1f
        var scaleY = 1f
        if (sensorOrientation == 0) {
            scaleX =
                if (!rotationRequired) {
                    viewWidth.toFloat() / previewH
                } else {
                    viewWidth.toFloat() / previewW
                }
            scaleY =
                if (!rotationRequired) {
                    viewHeight.toFloat() / previewW
                } else {
                    viewHeight.toFloat() / previewH
                }
        } else {
            scaleX =
                if (rotationRequired) {
                    viewWidth.toFloat() / previewH
                } else {
                    viewWidth.toFloat() / previewW
                }
            scaleY =
                if (rotationRequired) {
                    viewHeight.toFloat() / previewW
                } else {
                    viewHeight.toFloat() / previewH
                }
        }

        val fitScale = if (fitCenter) min(scaleX, scaleY) else max(scaleX, scaleY)
        val halfWidth = viewWidth / 2f
        val halfHeight = viewHeight / 2f

        val matrix = Matrix()
        if (rotationRequired) {
            matrix.setScale(
                1f / scaleX * fitScale,
                1f / scaleY * fitScale,
                halfWidth,
                halfHeight,
            )
        } else {
            matrix.setScale(
                viewHeight / viewWidth.toFloat() / scaleY * fitScale,
                viewWidth / viewHeight.toFloat() / scaleX * fitScale,
                halfWidth,
                halfHeight,
            )
        }

        matrix.postRotate(-displayRotationDeg.toFloat(), halfWidth, halfHeight)

        Log.i(
            TAG,
            "apply buffer=${previewW}x${previewH} view=${viewWidth}x${viewHeight} " +
                "sensor=$sensorOrientation displayDeg=$displayRotationDeg " +
                "relativeRotDeg=$relativeRotationDeg rotationRequired=$rotationRequired " +
                "encodeHintDeg=$encodeHintDeg matrixRotDeg=${-displayRotationDeg} " +
                "fitScale=$fitScale fitCenter=$fitCenter " +
                "lens=${if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) "front" else "back"}",
        )

        textureView.setTransform(matrix)
    }

    fun previewRotationDegrees(
        sensorOrientation: Int,
        displayDegrees: Int,
        lensFacing: Int,
    ): Int =
        if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
            (sensorOrientation + displayDegrees) % 360
        } else {
            (sensorOrientation - displayDegrees + 360) % 360
        }

    internal fun computeRelativeRotation(
        sensorOrientation: Int,
        deviceOrientationDegrees: Int,
        lensFacing: Int,
    ): Int {
        val sign =
            if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                1
            } else {
                -1
            }
        return (sensorOrientation - deviceOrientationDegrees * sign + 360) % 360
    }

    fun surfaceRotationToDegrees(rotation: Int): Int =
        when (rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
}
