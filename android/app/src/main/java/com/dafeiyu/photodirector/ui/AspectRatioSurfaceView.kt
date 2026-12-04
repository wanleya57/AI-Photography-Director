package com.dafeiyu.photodirector.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView

/**
 * 按相机输出宽高比自测量的 SurfaceView（对应复审 F04）。
 *
 * 旧实现：SurfaceView 全屏 match_parent，SurfaceView 默认按 View 宽高拉伸，
 * 竖屏时 4:3 预览被拉成 9:19.5 —— GT5 上看到的“明显非等比变形”就是这个。
 *
 * 现在：由调用方把实际预览尺寸传进来，View 以等比 Fit 的方式测量自身，
 * 外层 FrameLayout 居中；不再让系统把画面拉伸到整个窗口。
 */
class AspectRatioSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : SurfaceView(context, attrs) {

    private var aspectRatio = 0f

    fun setAspectRatio(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val ratio = width.toFloat() / height.toFloat()
        if (ratio != aspectRatio) {
            aspectRatio = ratio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (aspectRatio <= 0f || width == 0 || height == 0) {
            setMeasuredDimension(width, height)
            return
        }
        val viewRatio = width.toFloat() / height.toFloat()
        if (aspectRatio > viewRatio) {
            // 画面比容器更宽：以宽为准，上下留黑
            setMeasuredDimension(width, (width / aspectRatio).toInt().coerceAtLeast(1))
        } else {
            // 画面比容器更高：以高为准，左右留黑
            setMeasuredDimension((height * aspectRatio).toInt().coerceAtLeast(1), height)
        }
    }
}
