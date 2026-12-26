package com.tvcam.overlay.overlay

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.FrameLayout

/**
 * 悬浮窗根布局：当报警弹窗处于可聚焦状态时，拦截遥控器返回键（BACK / ESCAPE）用于一键收起弹窗。
 */
class OverlayRootFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var onBackKeyPressed: (() -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                return onBackKeyPressed != null
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (onBackKeyPressed?.invoke() == true) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
