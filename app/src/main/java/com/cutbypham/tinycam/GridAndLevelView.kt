package com.cutbypham.tinycam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2

/**
 * Tiny zero-allocation 3x3 rule-of-thirds grid + accelerometer horizon level bar.
 * Snaps bright green (#34C759) when within +/-1.5 degrees of horizontal or vertical level.
 */
class GridAndLevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs), SensorEventListener {

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
        strokeWidth = 1.5f
    }

    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var smoothDeg = 0f
    private var hasAccel = false

    fun start() {
        val s = accel ?: return
        sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val ax = event.values[0]
        val ay = event.values[1]
        // Compute angle relative to nearest 90-degree axis (-45..+45 deg)
        val rawDeg = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
        var mod = rawDeg % 90f
        if (mod > 45f) mod -= 90f
        if (mod < -45f) mod += 90f
        smoothDeg = if (!hasAccel) mod else smoothDeg * 0.80f + mod * 0.20f
        hasAccel = true
        invalidate()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 3x3 rule-of-thirds grid
        canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
        canvas.drawLine(2f * w / 3f, 0f, 2f * w / 3f, h, gridPaint)
        canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
        canvas.drawLine(0f, 2f * h / 3f, w, 2f * h / 3f, gridPaint)

        // Subtle center horizon level bar
        if (hasAccel) {
            val isLevel = abs(smoothDeg) <= 1.5f
            levelPaint.color = if (isLevel) 0xFF34C759.toInt() else 0x88FFFFFF.toInt()
            val halfLen = 28f * resources.displayMetrics.density
            val cx = w / 2f
            val cy = h / 2f
            canvas.save()
            canvas.rotate(-smoothDeg, cx, cy)
            canvas.drawLine(cx - halfLen, cy, cx + halfLen, cy, levelPaint)
            canvas.restore()
        }
    }
}
