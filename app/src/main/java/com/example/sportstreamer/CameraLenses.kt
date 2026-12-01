package com.example.sportstreamer

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import android.util.Size
import kotlin.math.PI
import kotlin.math.atan

/**
 * Объективы телефона: поиск широкоугольной камеры и подбор поддерживаемого размера кадра.
 *
 * Широкая камера в Android — это отдельный `cameraId` (иногда физическая камера внутри
 * логической), поэтому «широту» определяем не по названию модуля, а по расчётному углу
 * обзора: `2 · atan(ширина сенсора / (2 · фокусное расстояние))`. Макро- и depth-модули
 * при таком отборе отсеиваются сами — у них угол меньше основного.
 */
object CameraLenses {

    private const val TAG = "CameraLenses"

    /** Найденный объектив. */
    data class Lens(
        val id: String,
        val label: String,
        /** Горизонтальный угол обзора в градусах. */
        val fovDegrees: Int,
        /** Физическая камера внутри логической — открывается другим методом. */
        val physical: Boolean
    )

    /**
     * Тыловые объективы, отсортированные от самого широкого.
     *
     * Пустой список означает, что перечисление недоступно; один элемент — выбора нет.
     */
    fun backLenses(context: Context): List<Lens> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return emptyList()

        val found = mutableListOf<Lens>()
        val seenFov = mutableSetOf<Int>()

        try {
            for (id in manager.cameraIdList) {
                val chars = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
                if (chars.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) {
                    continue
                }

                // Если камера логическая, её модули доступны как физические камеры.
                for (physicalId in chars.physicalCameraIds) {
                    val physicalChars = runCatching { manager.getCameraCharacteristics(physicalId) }
                        .getOrNull() ?: continue
                    val fov = fovOf(physicalChars) ?: continue
                    val degrees = fov.toInt()
                    if (seenFov.add(degrees)) {
                        found += Lens(physicalId, "", degrees, physical = true)
                    }
                }

                val fov = fovOf(chars) ?: continue
                val degrees = fov.toInt()
                if (seenFov.add(degrees)) {
                    found += Lens(id, "", degrees, physical = false)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось перечислить камеры", e)
            return emptyList()
        }

        return found
            .sortedByDescending { it.fovDegrees }
            .mapIndexed { index, lens -> lens.copy(label = labelFor(index, lens.fovDegrees)) }
    }

    private fun labelFor(index: Int, fov: Int): String = when (index) {
        0 -> "Широкая ($fov°)"
        1 -> "Основная ($fov°)"
        else -> "Объектив ${index + 1} ($fov°)"
    }

    private fun fovOf(chars: CameraCharacteristics): Double? = runCatching {
        val physical = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull() ?: return null
        if (physical.width <= 0f || focal <= 0f) return null
        val radians = 2.0 * atan(physical.width / (2.0 * focal))
        radians * 180.0 / PI
    }.getOrNull()

    /**
     * Размер кадра, который выбранная камера действительно поддерживает.
     *
     * Широкая камера часто не умеет 1920x1080: без этой проверки `prepareVideo()` падает.
     * Возвращаем ближайший поддерживаемый размер не выше запрошенного.
     */
    fun supportedSize(context: Context, cameraId: String, width: Int, height: Int): Size {
        if (cameraId.isBlank()) return Size(width, height)
        return runCatching {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
                ?: return Size(width, height)
            val chars = manager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: return Size(width, height)
            val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(width, height)
            val targetRatio = width.toFloat() / height
            sizes
                .filter { it.height <= height && it.width <= width }
                .filter { kotlin.math.abs(it.width.toFloat() / it.height - targetRatio) < 0.35f }
                .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { kotlin.math.abs(it.height - height) }
                ?: Size(width, height)
        }.getOrElse {
            Log.w(TAG, "Не удалось получить размеры камеры $cameraId", it)
            Size(width, height)
        }
    }
}
