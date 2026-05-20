package com.example.voicecamera.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager

/** A single physical lens the user can cycle to. */
data class CameraEntry(
    val label: String,
    val cameraId: String,
    val facing: Int,
)

/**
 * Enumerates every camera id exposed by [CameraManager], in deterministic order:
 * back lenses first (sorted by id), then front lenses.
 */
object CameraEnumerator {

    fun enumerate(context: Context): List<CameraEntry> {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids =
            try {
                mgr.cameraIdList.toList()
            } catch (_: Throwable) {
                emptyList()
            }
        if (ids.isEmpty()) return emptyList()

        val res = context.resources
        val annotated =
            ids.mapNotNull { id ->
                val ch =
                    try {
                        mgr.getCameraCharacteristics(id)
                    } catch (_: Throwable) {
                        return@mapNotNull null
                    }
                val facing =
                    ch.get(CameraCharacteristics.LENS_FACING)
                        ?: return@mapNotNull null
                val labelBase =
                    when (facing) {
                        CameraCharacteristics.LENS_FACING_FRONT ->
                            res.getString(com.example.voicecamera.R.string.status_camera_front)
                                .trimEnd('.')
                        CameraCharacteristics.LENS_FACING_BACK ->
                            res.getString(com.example.voicecamera.R.string.status_camera_back)
                                .trimEnd('.')
                        else -> "Camera"
                    }
                Raw(id = id, facing = facing, labelBase = labelBase)
            }

        val sorted =
            annotated.sortedWith(
                compareBy({ it.facing != CameraCharacteristics.LENS_FACING_BACK }, { it.id }),
            )
        val byFacingCount = sorted.groupingBy { it.facing }.eachCount()
        var backN = 0
        var frontN = 0
        return sorted.map { raw ->
            val needsIndex = (byFacingCount[raw.facing] ?: 1) > 1
            val label =
                if (!needsIndex) {
                    raw.labelBase
                } else {
                    when (raw.facing) {
                        CameraCharacteristics.LENS_FACING_BACK -> "${raw.labelBase} #${++backN}"
                        CameraCharacteristics.LENS_FACING_FRONT -> "${raw.labelBase} #${++frontN}"
                        else -> raw.labelBase
                    }
                }
            CameraEntry(label = label, cameraId = raw.id, facing = raw.facing)
        }
    }

    private data class Raw(
        val id: String,
        val facing: Int,
        val labelBase: String,
    )
}
