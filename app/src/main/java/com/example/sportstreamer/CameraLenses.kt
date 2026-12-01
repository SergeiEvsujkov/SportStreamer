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
        val physical: Boolean,
        /** Направление камеры: тыловая или фронтальная. */
        val facing: Int
    )

    /**
     * Доступные объективы: тыловые от самого широкого, затем фронтальная.
     *
     * Пустой список означает, что перечисление недоступно; один элемент — выбора нет.
     */
    fun availableLenses(context: Context): List<Lens> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return emptyList()

        val back = mutableListOf<Lens>()
        val front = mutableListOf<Lens>()
        val external = mutableListOf<Lens>()
        val seen = mutableSetOf<String>()

        try {
            Log.i(TAG, "список камер: ${manager.cameraIdList.joinToString()}")
            for (id in manager.cameraIdList) {
                val chars = runCatching { manager.getCameraCharacteristics(id) }
                    .onFailure { Log.w(TAG, "характеристики камеры $id недоступны", it) }
                    .getOrNull() ?: continue

                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                val isBack = facing == CameraCharacteristics.LENS_FACING_BACK
                val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
                val isExternal = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
                if (!isBack && !isFront && !isExternal) continue

                // Если камера логическая, её модули доступны как физические камеры.
                if (isBack) {
                    for (physicalId in chars.physicalCameraIds) {
                        val physicalChars = runCatching { manager.getCameraCharacteristics(physicalId) }
                            .getOrNull() ?: continue
                        val degrees = fovOf(physicalChars)?.toInt() ?: continue
                        if (seen.add("p$physicalId")) {
                            back += Lens(physicalId, "", degrees, true, CameraCharacteristics.LENS_FACING_BACK)
                        }
                    }
                }

                val degrees = fovOf(chars)?.toInt() ?: 0
                Log.i(TAG, "камера $id: лицо=$facing, угол=${degrees}°, физических=${chars.physicalCameraIds.size}")
                if (seen.add(id)) {
                    val lens = Lens(id, "", degrees, false, facing ?: CameraCharacteristics.LENS_FACING_BACK)
                    when {
                        isBack -> back += lens
                        isFront -> front += lens
                        else -> external += lens
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Не удалось перечислить камеры", e)
            return emptyList()
        }

        val sortedBack = back.sortedByDescending { it.fovDegrees }
        val ordered = sortedBack
            .mapIndexed { index, lens ->
                lens.copy(label = backLabelFor(index, sortedBack.size, lens.fovDegrees))
            } +
            front.map { lens -> lens.copy(label = "Фронтальная (${lens.fovDegrees}°)") } +
            external.map { lens ->
                lens.copy(label = if (lens.fovDegrees > 0) "Внешняя (${lens.fovDegrees}°)" else "Внешняя USB")
            }

        Log.i(TAG, "итог: ${ordered.map { it.id + "=" + it.label }}")
        return ordered
    }

    /**
     * Подпись тыловой камеры.
     *
     * Если тыловая одна — это просто основная. Когда их несколько, самая широкая
     * по углу становится «Широкой», следующая — «Основной».
     */
    private fun backLabelFor(index: Int, count: Int, fov: Int): String = when {
        count <= 1 -> "Основная ($fov°)"
        index == 0 -> "Широкая ($fov°)"
        index == 1 -> "Основная ($fov°)"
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
     * Id тыловой камеры, которую система открывает по умолчанию.
     *
     * Нужен, чтобы в настройках всегда был отмечен реальный пункт, а не пустой выбор.
     */
    fun defaultBackId(context: Context): String = runCatching {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return ""
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        } ?: ""
    }.getOrElse { "" }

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
