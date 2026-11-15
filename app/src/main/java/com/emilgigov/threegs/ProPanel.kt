package com.emilgigov.threegs

import android.content.Context
import android.graphics.Typeface
import android.hardware.camera2.CaptureRequest
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** The Pro tab: a row of ISO, shutter, white balance, focus and EV, each opening a dial. */
class ProPanel(
    private val context: Context,
    private val row: LinearLayout,
    private val dial: DialView,
    private val listener: Listener,
) {
    interface Listener {
        fun onManualChanged(manual: CameraController.Manual)
        fun onEvChanged(ev: Int)
        fun onDialOpen(open: Boolean)
    }

    private enum class Param(val title: String) { ISO("ISO"), SHUTTER("Shutter"), WB("WB"), FOCUS("Focus"), EV("EV") }

    /** One stop on a dial; a null value means the camera decides. */
    private class Stop(val label: String, val value: Double?)

    private val stops = Param.entries.associateWith { listOf(Stop("Auto", null)) }.toMutableMap()
    private val selected = IntArray(Param.entries.size)
    private val values = Param.entries.map { TextView(context) }
    private var open: Param? = null
    private var meterIso = 0
    private var meterExposure = 0L

    /** The cells, so the activity can keep them upright when the phone turns. */
    val cells: List<View>

    init {
        cells = Param.entries.map { param ->
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(TextView(context).apply {
                    text = param.title.uppercase()
                    textSize = 9f
                    letterSpacing = 0.12f
                    gravity = Gravity.CENTER
                    setTextColor(context.getColor(R.color.paper_dim))
                })
                addView(values[param.ordinal].apply {
                    textSize = 13f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                setOnClickListener { toggle(param) }
                row.addView(this, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            }
        }
        dial.onIndexChanged = { i -> open?.let { selected[it.ordinal] = i; applied(it) } }
    }

    /** Rebuilds the dials for the lens that just opened, keeping the nearest value to what was set. */
    fun configure(info: CameraController.Info, ev: Int) {
        rebuild(Param.ISO, listOf(Stop("Auto", null)) + ISO_STOPS.filter { it in info.isoRange }.map { Stop(it.toString(), it.toDouble()) })
        rebuild(Param.SHUTTER, listOf(Stop("Auto", null)) + SHUTTER_STOPS.filter { it in info.exposureRange }.map { Stop(formatShutter(it), it.toDouble()) })
        rebuild(Param.WB, WB_PRESETS.filter { it.first in info.awbModes }.map { Stop(it.second, it.first.toDouble()) }.ifEmpty { listOf(Stop("Auto", 1.0)) })
        val focus = ArrayList<Stop>().apply { add(Stop("Auto", null)) }
        if (info.minFocus > 0f) {
            for (i in 0..23) {
                val d = info.minFocus * (i / 23f) * (i / 23f)
                focus += Stop(formatDistance(d), d.toDouble())
            }
        }
        rebuild(Param.FOCUS, focus)
        rebuild(Param.EV, info.evRange.map { Stop(formatEv(it * info.evStep), it.toDouble()) }.ifEmpty { listOf(Stop("0", 0.0)) })
        setEv(ev)
        if (open == Param.FOCUS && info.minFocus <= 0f) close()
        open?.let { dial.show(stops.getValue(it).map { s -> s.label }, selected[it.ordinal]) }
        refresh()
    }

    private fun rebuild(param: Param, list: List<Stop>) {
        val previous = stops.getValue(param)[selected[param.ordinal]].value
        stops[param] = list
        selected[param.ordinal] = if (previous == null) 0 else list.indices.minBy { abs((list[it].value ?: Double.MAX_VALUE) - previous) }
    }

    fun manual() = CameraController.Manual(
        iso = value(Param.ISO)?.toInt(),
        shutterNs = value(Param.SHUTTER)?.toLong(),
        awb = value(Param.WB)?.toInt() ?: CaptureRequest.CONTROL_AWB_MODE_AUTO,
        focus = value(Param.FOCUS)?.toFloat(),
    )

    /** True when ISO or shutter is set by hand, which takes the camera's metering out of the loop. */
    val exposureManual get() = value(Param.ISO) != null || value(Param.SHUTTER) != null

    private fun value(p: Param) = stops.getValue(p)[selected[p.ordinal]].value

    fun setEv(ev: Int) {
        val list = stops.getValue(Param.EV)
        selected[Param.EV.ordinal] = list.indices.minBy { abs((list[it].value ?: 0.0) - ev) }
        if (open == Param.EV) dial.show(list.map { it.label }, selected[Param.EV.ordinal])
        refresh()
    }

    fun onMeter(iso: Int, exposureNs: Long) {
        meterIso = iso
        meterExposure = exposureNs
        refresh()
    }

    fun close() {
        if (open == null) return
        open = null
        dial.visibility = View.GONE
        listener.onDialOpen(false)
        refresh()
    }

    private fun toggle(param: Param) {
        if (!enabled(param)) return
        if (open == param) {
            close()
            return
        }
        open = param
        dial.show(stops.getValue(param).map { it.label }, selected[param.ordinal])
        dial.visibility = View.VISIBLE
        listener.onDialOpen(true)
        refresh()
    }

    private fun enabled(param: Param) = when (param) {
        Param.FOCUS -> stops.getValue(param).size > 1
        Param.EV -> !exposureManual
        else -> true
    }

    private fun applied(param: Param) {
        if (param == Param.EV) {
            listener.onEvChanged(value(Param.EV)?.toInt() ?: 0)
        } else {
            listener.onManualChanged(manual())
        }
        refresh()
    }

    private fun refresh() {
        Param.entries.forEach { p ->
            val isAuto = value(p) == null
            values[p.ordinal].text = when {
                p == Param.ISO && isAuto && meterIso > 0 -> "A $meterIso"
                p == Param.SHUTTER && isAuto && meterExposure > 0 -> "A ${formatShutter(meterExposure)}"
                p == Param.FOCUS && !enabled(p) -> "Fixed"
                p == Param.EV && !enabled(p) -> "-"
                else -> stops.getValue(p)[selected[p.ordinal]].label
            }
            val active = open == p || (!isAuto && p != Param.EV && p != Param.WB) || (p == Param.WB && selected[p.ordinal] != 0)
            values[p.ordinal].setTextColor(context.getColor(if (active) R.color.amber else R.color.paper))
            cells[p.ordinal].alpha = if (enabled(p)) 1f else 0.4f
        }
    }

    private fun formatShutter(ns: Long): String {
        if (ns >= 950_000_000L) return "${(ns / 1e9).roundToInt()}\""
        return "1/${(1e9 / ns).roundToLong()}"
    }

    private fun formatDistance(diopters: Float): String {
        if (diopters <= 0f) return "∞"
        val metres = 1f / diopters
        return if (metres >= 1f) String.format("%.1fm", metres) else "${(metres * 100).roundToInt()}cm"
    }

    private fun formatEv(stops: Float) = if (abs(stops) < 0.01f) "0" else String.format("%+.1f", stops)

    companion object {
        private val ISO_STOPS = listOf(
            50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800,
        )
        private val SHUTTER_STOPS = listOf(8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250, 200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4, 3, 2)
            .map { 1_000_000_000L / it } + listOf(1, 2, 4, 8, 15, 30).map { it * 1_000_000_000L }
        private val WB_PRESETS = listOf(
            CaptureRequest.CONTROL_AWB_MODE_AUTO to "Auto",
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Sun",
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloud",
            CaptureRequest.CONTROL_AWB_MODE_SHADE to "Shade",
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Fluor",
        )
    }
}
