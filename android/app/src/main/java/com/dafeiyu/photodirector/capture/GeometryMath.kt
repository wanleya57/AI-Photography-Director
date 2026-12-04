package com.dafeiyu.photodirector.capture

import kotlin.math.abs

/**
 * 采集几何的纯计算（对应复审 F03 / F04）。
 *
 * 刻意不依赖 Android 框架：传感器方向、显示旋转、支持尺寸都由调用方从
 * CameraCharacteristics / StreamConfigurationMap 读出后传进来，便于 JVM 单测。
 *
 * 命名约定（复审 F03 要求）：
 * - rotationConstant：Surface.ROTATION_0/90/180/270 常量 0..3，只用于 ARCore setDisplayGeometry；
 * - rotationDegrees：0/90/180/270 角度，只用于 JPEG_ORIENTATION 计算；
 * - 两者绝不互相传参。
 */
object GeometryMath {

    const val DEFAULT_MAX_JPEG_PIXELS: Long = 12_000_000L
    const val DEFAULT_MAX_ANALYSIS_PIXELS: Long = 640L * 480L

    /** Surface.ROTATION_* 常量 -> 角度。非法值显式返回 0 并由调用方记录。 */
    fun displayRotationDegrees(rotationConstant: Int): Int = when (rotationConstant) {
        0, 1, 2, 3 -> rotationConstant * 90
        else -> 0
    }

    /**
     * JPEG_ORIENTATION：把“已解码像素缓冲区”转到正立所需的顺时针角度（0/90/180/270）。
     * 语义等价 EXIF Orientation 1/6/3/8，不是 display rotation 原值。
     */
    fun jpegOrientationDegrees(
        sensorOrientation: Int,
        displayRotationConstant: Int,
        frontFacing: Boolean
    ): Int {
        val rotation = displayRotationDegrees(displayRotationConstant)
        val raw = if (frontFacing) {
            (sensorOrientation + rotation) % 360
        } else {
            (sensorOrientation - rotation + 360) % 360
        }
        val normalized = ((raw % 360) + 360) % 360
        return if (normalized in setOf(0, 90, 180, 270)) normalized else 0
    }

    /**
     * ARCore 背景 UV 是否可用：必须非空且每个值都是有限数。
     * 注意 isFinite 同时挡住 NaN 和 ±Inf；老实现只看 isNaN 会放过 Inf。
     */
    fun isFiniteUv(uv: FloatArray?): Boolean =
        uv != null && uv.isNotEmpty() && uv.all { it.isFinite() }

    /**
     * JPEG 候选尺寸策略（F02）：
     * 1) 在 <= maxPixels 的候选里选面积最大的；
     * 2) 全部超出上限时，选最小的一个（而不是继续选最大的，避免 48MP 级输出）；
     * 3) 列表为空返回 null，调用方必须显式失败，不允许假装 1920x1080 存在。
     */
    fun chooseJpegSize(sizes: List<IntArray>, maxPixels: Long = DEFAULT_MAX_JPEG_PIXELS): IntArray? {
        if (sizes.isEmpty()) return null
        val valid = sizes.filter { it.size >= 2 && it[0] > 0 && it[1] > 0 }
        if (valid.isEmpty()) return null
        val capped = valid.filter { it[0].toLong() * it[1].toLong() <= maxPixels }
        val pool = if (capped.isNotEmpty()) capped else valid
        return if (capped.isNotEmpty()) {
            pool.maxByOrNull { it[0].toLong() * it[1].toLong() }
        } else {
            pool.minByOrNull { it[0].toLong() * it[1].toLong() }
        }
    }

    /**
     * 预览尺寸策略（F04）：优先与视口宽高比一致、且面积不超过 maxPixels 的最大尺寸；
     * 没有同比例候选时选比例最接近的；都不满足则选面积最小的，保证可用。
     *
     * 注意：Camera2 输出缓冲是传感器坐标，竖屏时由显示端旋转 90/270；
     * 因此比例比较同时接受 w/h 与 h/w，避免竖屏视口把 16:9 流误判成不匹配。
     */
    fun choosePreviewSize(
        sizes: List<IntArray>,
        viewWidth: Int,
        viewHeight: Int,
        maxPixels: Long = 4_000_000L
    ): IntArray? {
        if (sizes.isEmpty()) return null
        val valid = sizes.filter { it.size >= 2 && it[0] > 0 && it[1] > 0 }
        if (valid.isEmpty()) return null
        if (viewWidth <= 0 || viewHeight <= 0) {
            return valid.minByOrNull { it[0].toLong() * it[1].toLong() }
        }
        val viewAspect = viewWidth.toDouble() / viewHeight.toDouble()
        val capped = valid.filter { it[0].toLong() * it[1].toLong() <= maxPixels }
        val pool = if (capped.isNotEmpty()) capped else valid
        return pool.minByOrNull { size ->
            val aspect = size[0].toDouble() / size[1].toDouble()
            // 先按比例差排序（越小越好，允许横竖互换），比例相同再取面积大的
            val aspectPenalty = minOf(abs(aspect - viewAspect), abs(1.0 / aspect - viewAspect)) * 1000.0
            val areaBonus = -size[0].toLong() * size[1].toLong() / 1_000_000.0
            aspectPenalty + areaBonus
        }
    }

    /**
     * 低分辨率 YUV 分析流尺寸选择（对齐 4:3 成片 FOV 且受像素上限约束）。
     * 在 <= maxPixels 中优先选宽高比最接近 targetWidth:targetHeight 且面积最大的尺寸；
     * 若全部超出上限，则返回面积最小的有效尺寸，列表为空返回 null。
     */
    fun chooseAnalysisSize(
        sizes: List<IntArray>,
        targetWidth: Int = 4,
        targetHeight: Int = 3,
        maxPixels: Long = DEFAULT_MAX_ANALYSIS_PIXELS
    ): IntArray? {
        if (sizes.isEmpty()) return null
        val valid = sizes.filter { it.size >= 2 && it[0] > 0 && it[1] > 0 }
        if (valid.isEmpty()) return null
        val capped = valid.filter { it[0].toLong() * it[1].toLong() <= maxPixels }
        if (capped.isEmpty()) {
            return valid.minByOrNull { it[0].toLong() * it[1].toLong() }
        }
        return choosePreviewSize(capped, targetWidth, targetHeight, maxPixels)
    }

    /**
     * 通用机型原生宽高比选择：优先用 SENSOR_INFO_ACTIVE_ARRAY_SIZE，
     * 缺失时退回已选 JPEG 尺寸比例，最后退回 4:3 默认值（兼容 4:3 / 16:9 / 3:2 / 1:1 各类传感器）。
     */
    fun chooseNativeAspect(
        activeArrayWidth: Int,
        activeArrayHeight: Int,
        jpegWidth: Int,
        jpegHeight: Int
    ): IntArray = when {
        activeArrayWidth > 0 && activeArrayHeight > 0 -> intArrayOf(activeArrayWidth, activeArrayHeight)
        jpegWidth > 0 && jpegHeight > 0 -> intArrayOf(jpegWidth, jpegHeight)
        else -> intArrayOf(4, 3)
    }

    /**
     * 按设备真实支持的 CONTROL_AF_AVAILABLE_MODES 选择预览/连拍 AF 模式，
     * 避免定焦/老旧 LEGACY 设备因设置不支持的 AF_MODE 触发 HAL 异常。
     * 常量值等价 CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE(4) / AUTO(1)。
     */
    fun chooseRepeatingAfMode(availableModes: IntArray?): Int? {
        if (availableModes == null || availableModes.isEmpty()) return null
        return when {
            availableModes.contains(4) -> 4
            availableModes.contains(1) -> 1
            else -> null
        }
    }

    /** 仅当设备明确支持 CONTROL_AF_MODE_AUTO(1) 时才在预捕阶段触发 AF_TRIGGER_START。 */
    fun supportsAutoAfTrigger(availableModes: IntArray?): Boolean =
        availableModes != null && availableModes.contains(1)

    /**
     * 预览流 buffer 是传感器坐标，显示端按 JPEG_ORIENTATION 旋转；
     * 90/270 时显示宽高需要交换，不能直接用 display rotation 常量判断。
     */
    fun previewDisplaySize(streamWidth: Int, streamHeight: Int, jpegOrientation: Int): IntArray =
        if (jpegOrientation == 90 || jpegOrientation == 270) {
            intArrayOf(streamHeight, streamWidth)
        } else {
            intArrayOf(streamWidth, streamHeight)
        }

    /**
     * 记录用中心裁剪框 [left, top, right, bottom)：预览流显示在视口上时，被裁掉的像素区域。
     * 宽高比一致时返回整幅；不做拉伸，只做 Fit/CenterCrop 记录。
     */
    fun centerCropRect(streamWidth: Int, streamHeight: Int, viewWidth: Int, viewHeight: Int): IntArray {
        if (streamWidth <= 0 || streamHeight <= 0) return intArrayOf(0, 0, 0, 0)
        if (viewWidth <= 0 || viewHeight <= 0) {
            return intArrayOf(0, 0, streamWidth, streamHeight)
        }
        val streamAspect = streamWidth.toDouble() / streamHeight.toDouble()
        val viewAspect = viewWidth.toDouble() / viewHeight.toDouble()
        return when {
            streamAspect > viewAspect -> {
                val targetWidth = (streamHeight * viewAspect).toInt().coerceIn(1, streamWidth)
                val left = (streamWidth - targetWidth) / 2
                intArrayOf(left, 0, left + targetWidth, streamHeight)
            }
            streamAspect < viewAspect -> {
                val targetHeight = (streamWidth / viewAspect).toInt().coerceIn(1, streamHeight)
                val top = (streamHeight - targetHeight) / 2
                intArrayOf(0, top, streamWidth, top + targetHeight)
            }
            else -> intArrayOf(0, 0, streamWidth, streamHeight)
        }
    }
}
