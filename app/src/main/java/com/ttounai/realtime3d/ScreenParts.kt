package com.ttounai.realtime3d

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.opengl.GLES30
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.LinearLayout

// 2つの画面で共通に使う部品

fun Activity.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

fun Activity.panelButton(label: String): Button {
    val view = Button(this)
    view.text = label
    view.isAllCaps = false
    view.textSize = 14f
    view.setTextColor(Color.WHITE)
    view.background = roundedShape(0xFF1E3246.toInt())
    view.minHeight = dp(46)
    view.setPadding(dp(4), 0, dp(4), 0)
    view.stateListAnimator = null
    return view
}

fun Activity.buttonRow(vararg views: View): View {
    val line = LinearLayout(this)
    for (view in views) {
        val place = LinearLayout.LayoutParams(0, dp(46), 1f)
        place.setMargins(dp(3), dp(3), dp(3), dp(3))
        line.addView(view, place)
    }
    return line
}

fun Activity.roundedShape(color: Int): GradientDrawable {
    val shape = GradientDrawable()
    shape.setColor(color)
    shape.cornerRadius = dp(8).toFloat()
    return shape
}

fun Activity.hideSystemBars() {
    val controller = window.insetsController
    if (controller != null) {
        controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsets.Type.systemBars())
    }
}

fun createGlProgram(vertex: String, fragment: String): Int {
    val id = GLES30.glCreateProgram()
    for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment)) {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException(GLES30.glGetShaderInfoLog(shader))
        GLES30.glAttachShader(id, shader)
    }
    GLES30.glLinkProgram(id)
    return id
}
