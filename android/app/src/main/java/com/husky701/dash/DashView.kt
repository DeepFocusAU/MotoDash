// DashView.kt - draws the dash pages on the Note 10's screen, portrait (1080x2280).
//
// Layout follows a modern portrait adventure-bike TFT: vertical tacho down the left,
// status chips and a gear box top right, gauges, and a big speed figure at the bottom.
// Styling is a dark slate gradient, a pale sage segmented tacho that widens with rpm,
// a red zone, a yellow gear on a grey block and thin orange accents.
//
// Pages (1 tap cycles): Main -> Fuel -> Trip -> Tyres -> (Map: opens MotoNav) -> Diagnostics
// -> MotoScan (fault codes; only with the engine off and node firmware 2.0+).
// All logic lives in Dash; this class only draws.
package com.husky701.dash

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@SuppressLint("ViewConstructor")
class DashView(context: Context, private val dash: Dash) : View(context) {

    /** Draw the minimalist tacho strip instead of the full dash. */
    var compact = false

    // ---- palette ----
    private val bgTop = Color.rgb(36, 50, 57)
    private val bgBottom = Color.rgb(10, 16, 19)
    private val text = Color.WHITE
    // L/Power: labels, scales and outlines dimmer (fewer lit OLED pixels); the readings stay white
    private val label get() = if (dash.lowPower) Color.rgb(88, 92, 94) else Color.rgb(150, 165, 168)
    private val faint get() = if (dash.lowPower) Color.rgb(40, 44, 46) else Color.rgb(70, 86, 90)
    private val panel = Color.argb(120, 8, 14, 17)
    private val orange = Color.rgb(242, 160, 30)
    private val sage = Color.rgb(196, 210, 186)
    private val sageEdge = Color.rgb(120, 140, 128)
    private val segOff = Color.argb(150, 20, 30, 34)
    private val segOffEdge = Color.rgb(78, 96, 92)
    private val red = Color.rgb(222, 48, 44)
    private val redOff = Color.rgb(92, 30, 30)
    private val amber = Color.rgb(255, 191, 0)
    private val amberOff = Color.rgb(84, 66, 20)
    private val blue = Color.rgb(60, 140, 255)
    private val blueOff = Color.rgb(22, 44, 78)
    private val blueEdge = Color.rgb(130, 180, 255)
    private val green = Color.rgb(70, 230, 90)
    private val cyan = Color.rgb(60, 220, 230)
    private val gearBlock = Color.rgb(58, 70, 74)
    private val yellow = Color.rgb(255, 212, 0)

    private val bgPaint = Paint()
    private val glowPaint = Paint()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
    private val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD) }
    private val labels = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
    private val mono = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    private val rect = RectF()
    private val path = Path()

    private val frameLoop = object : Runnable {
        override fun run() {
            dash.tick()
            invalidate()
            // L/Power: a few redraws a second instead of every screen frame
            if (dash.lowPower) postDelayed(this, DashConfig.LOW_POWER_FRAME_MS) else postOnAnimation(this)
        }
    }

    /**
     * L/Power look: everything drawn through this goes grey (brightened a little, so dim colours
     * like the red zone stay readable), on plain black. On the Note 10's OLED black pixels are off.
     */
    private val monoPaint = Paint().apply {
        val g = 1.25f
        colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            0.299f * g, 0.587f * g, 0.114f * g, 0f, 0f,
            0.299f * g, 0.587f * g, 0.114f * g, 0f, 0f,
            0.299f * g, 0.587f * g, 0.114f * g, 0f, 0f,
            0f, 0f, 0f, 1f, 0f)))
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); postOnAnimation(frameLoop); registerCell() }
    override fun onDetachedFromWindow() { removeCallbacks(frameLoop); unregisterCell(); super.onDetachedFromWindow() }

    // Handlebar remote: the dash overlay window often holds key focus (full dash, and the strip), so the
    // remote keys arrive here, not at MainActivity. Route them through the same handler. (In the app the
    // Activity consumes matched keys first, so this only fires for the overlay or for unmatched keys.)
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (DashRemote.handleKey(context, dash, event)) { invalidate(); return true }
        return super.dispatchKeyEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bgPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), bgTop, bgBottom, Shader.TileMode.CLAMP)
        glowPaint.shader = RadialGradient(w * 0.62f, h * 0.30f, w * 0.75f,
            Color.argb(60, 120, 150, 155), Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }

    // ---- touch: buttons are registered while drawing; swipe left/right changes page ----
    /** [hold]: what a long press does, if anything. */
    private class Btn(val r: RectF, val hold: (() -> Unit)? = null, val action: () -> Unit)
    private val buttons = ArrayList<Btn>()
    private var downX = 0f
    private var downY = 0f

    private var multiTouch = false
    private var held = false          // a long press fired: the lift is not a tap
    private val holdTimer = Runnable {
        val b = buttons.lastOrNull { it.r.contains(downX, downY) }?.hold ?: return@Runnable
        held = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        b()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; multiTouch = false; held = false
                removeCallbacks(holdTimer)
                if (buttons.lastOrNull { it.r.contains(e.x, e.y) }?.hold != null)
                    postDelayed(holdTimer, android.view.ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> if (kotlin.math.abs(e.x - downX) > W * 0.04f || kotlin.math.abs(e.y - downY) > W * 0.04f) removeCallbacks(holdTimer)
            MotionEvent.ACTION_CANCEL -> removeCallbacks(holdTimer)
            MotionEvent.ACTION_POINTER_DOWN -> { multiTouch = true; removeCallbacks(holdTimer) }   // pinch: no swipe or tap
            MotionEvent.ACTION_UP -> if (removeCallbacks(holdTimer).let { !multiTouch && !held }) {
                val dx = e.x - downX
                val dy = e.y - downY
                val slop = W * 0.04f
                if (!compact && kotlin.math.abs(dx) > W * 0.15f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.3f) {
                    if (!dash.overlayOpen) {
                        dash.swipe(if (dx < 0) 1 else -1)
                        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    }
                } else if (compact && kotlin.math.abs(dx) > W * 0.15f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.3f) {
                    // strip: swipe left or right = the other map app
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    dash.swapMapApp()
                } else if (kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.3f &&
                           kotlin.math.abs(dy) > (if (compact) H * 0.25f else H * 0.10f)) {
                    // swipe down: map + strip; swipe up on the strip: back to the full dash;
                    // swipe down on the strip: hide it for a while, so the map app's own bottom
                    // controls (e.g. Google Maps' End navigation) can be reached
                    if (compact && dy < 0) { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); dash.closeSplit() }
                    else if (compact && dy > 0) { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); // MotoNav has a DASH button to bring the strip back, so it stays hidden until that's
                        // pressed (Damien, 2026-12-13). Google Maps has none: there it comes back by itself.
                        SplitScreen.hideStripFor(context, if (dash.mapApp == Dash.MapApp.MOTONAV) 0L else DashConfig.STRIP_HIDE_MS) }
                    else if (!compact && dy > 0 && !dash.overlayOpen) { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); dash.openSplit() }
                } else if (kotlin.math.abs(dx) < slop && kotlin.math.abs(dy) < slop) {
                    // last drawn = on top
                    for (i in buttons.indices.reversed()) {
                        if (buttons[i].r.contains(e.x, e.y)) {
                            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                            buttons[i].action()
                            break
                        }
                    }
                }
            }
        }
        return true
    }

    /** A touch button: drawn now, active until the next frame. */
    private fun button(c: Canvas, l: Float, t: Float, r: Float, b: Float, label: String,
                       primary: Boolean = false, selected: Boolean = false, enabled: Boolean = true,
                       hold: (() -> Unit)? = null, action: () -> Unit) {
        val box = RectF(l, t, r, b)
        val h = b - t
        val rad = h * 0.22f
        when {
            selected -> { fill.color = sage; c.drawRoundRect(box, rad, rad, fill) }
            primary -> { fill.color = orange; c.drawRoundRect(box, rad, rad, fill) }
            else -> {
                fill.color = Color.argb(200, 30, 42, 47)
                c.drawRoundRect(box, rad, rad, fill)
                stroke.color = if (enabled) Color.argb(160, 150, 170, 172) else faint
                stroke.strokeWidth = 2.5f
                c.drawRoundRect(box, rad, rad, stroke)
            }
        }
        labels.textAlign = Paint.Align.CENTER
        labels.isFakeBoldText = true
        labels.textSize = h * 0.40f
        val tw = labels.measureText(label)
        if (tw > (r - l) * 0.88f) labels.textSize *= (r - l) * 0.88f / tw
        labels.color = when { selected || primary -> Color.BLACK; enabled -> text; else -> faint }
        c.drawText(label, box.centerX(), box.centerY() + labels.textSize * 0.36f, labels)
        labels.isFakeBoldText = false
        if (enabled) buttons.add(Btn(box, hold, action))
    }

    /** Colour for anything that comes from the bike's CAN bus: grey when there's no CAN data. */
    private fun canCol(col: Int) = if (dash.canOk) col else faint

    private fun flashOn() = (SystemClock.elapsedRealtime() / DashConfig.ALARM_FLASH_MS) % 2 == 0L
    private fun shiftFlashOn() = (SystemClock.elapsedRealtime() / DashConfig.SHIFT_FLASH_MS) % 2 == 0L
    private val alive get() = dash.alive
    private val t get() = dash.parser.latest
    private val W get() = width.toFloat()
    private val H get() = height.toFloat()

    /** Main page: white when all is well, the status colour otherwise. */
    private fun mainColour(l: Level): Int = if (l == Level.GOOD) text else levelColour(l)

    private fun levelColour(l: Level): Int = when (l) {
        Level.NONE -> label
        Level.COLD -> blue
        Level.GOOD -> sage
        Level.WARN -> amber
        Level.BAD -> if (flashOn()) red else faint
    }

    override fun onDraw(c: Canvas) {
        val low = dash.lowPower
        if (low) c.drawColor(Color.BLACK) else c.drawRect(0f, 0f, W, H, bgPaint)
        buttons.clear()
        // behind the map window the activity draws plain background; the overlay draws the dash
        if (SplitScreen.showing && !SplitScreen.isOverlay(this)) return
        if (!low) c.drawRect(0f, 0f, W, H, glowPaint)
        // L/Power: the dash in grey; warnings stay in colour on top (drawn after the restore)
        val layer = if (low) c.saveLayer(null, monoPaint) else -1
        if (compact) {
            drawCompact(c)
            if (layer >= 0) c.restoreToCount(layer)
            dash.alert?.let { drawAlert(c, it) }
            dash.toast?.let { drawToast(c, it) }
            return
        }
        when (dash.page) {
            Dash.Page.MAIN -> drawMain(c)
            Dash.Page.FUEL -> drawFuel(c)
            Dash.Page.TRIP -> drawTrip(c)
            Dash.Page.TYRES -> drawTyres(c)
            Dash.Page.DIAG -> drawDiag(c)
            Dash.Page.SCAN -> drawScan(c)
        }
        if (dash.page != Dash.Page.MAIN) drawPageDots(c)      // main page: the turn-by-turn row uses the bottom
        if (dash.page == Dash.Page.MAIN) {
            if (!alive) drawNoLink(c, "NO LINK", H * 0.56f, H * 0.07f)
            else if (!dash.canOk) drawNoLink(c, "NO CAN DATA", H * 0.56f, H * 0.07f)
        }
        if (dash.fuel.editing) drawFuelEditor(c)
        if (dash.tpms.pairing) drawPairing(c)
        if (layer >= 0) c.restoreToCount(layer)
        dash.alert?.let { drawAlert(c, it) }
        dash.toast?.let { drawToast(c, it) }
        DashRemote.learnStep?.let { drawRemoteLearn(c, it) }
    }

    /** Handlebar remote setup: a modal prompt to press each control in turn; capture is in MainActivity. */
    private fun drawRemoteLearn(c: Canvas, step: Int) {
        val prompts = listOf("WHEEL UP", "WHEEL DOWN", "WHEEL PUSH", "BACK BUTTON", "NEXT BUTTON")
        val r = drawSheet(c, "SET UP REMOTE", listOf("Pair the remote first, then press each control"), tall = true)
        mono.textAlign = Paint.Align.CENTER
        mono.color = label
        mono.textSize = H * 0.028f
        c.drawText("Step ${step + 1} of ${prompts.size}", r.centerX(), r.top + H * 0.13f, mono)
        digits.textAlign = Paint.Align.CENTER
        digits.color = label
        digits.textSize = H * 0.028f
        c.drawText("press", r.centerX(), r.top + H * 0.24f, digits)
        digits.color = orange
        digits.textSize = H * 0.050f
        c.drawText(prompts[step.coerceIn(0, prompts.lastIndex)], r.centerX(), r.top + H * 0.34f, digits)
        // CANCEL sits well above the help line at the sheet bottom.
        val bw = r.width() * 0.5f
        val bx = r.centerX() - bw / 2f
        val by = r.bottom - H * 0.17f
        button(c, bx, by, bx + bw, by + H * 0.055f, "CANCEL") { DashRemote.learnStep = null }
    }

    // ================================================================== shared pieces
    private fun clockText(): String = String.format(Locale.US, "%02d:%02d", dash.now.hour, dash.now.minute)

    /** Title (orange) top left, clock top right, orange rule underneath. Optional centre text. */
    private fun drawHeader(c: Canvas, title: String, centre: String? = null, centreCol: Int = text, phoneBattery: Boolean = false) {
        // Header text sits 2 mm higher than it used to (Damien, 2026-12-13); the orange rule stays put.
        val base = H * 0.058f - 2f / 25.4f * resources.displayMetrics.ydpi
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.030f
        labels.color = orange
        labels.isFakeBoldText = true
        val titleW = if (phoneBattery) drawPhoneBattery(c, W * 0.06f, base) else {
            c.drawText(title, W * 0.06f, base, labels)
            labels.measureText(title)
        }
        labels.textSize = H * 0.030f
        labels.isFakeBoldText = true
        val chipX = W * 0.06f + titleW + W * 0.025f

        // Mobile coverage bars, just left of the clock (main page only, beside the phone battery/clock).
        digits.textSize = H * HEADER_DIGITS
        val clockLeftRaw = W * 0.94f - digits.measureText(clockText())
        val barsW = if (phoneBattery) drawSignalBars(c, clockLeftRaw - W * 0.012f, base) else 0f

        // SIM and L/P tags, stacked in the clock's height between the title (or battery %) and the
        // clock/bars, and only drawn where they clear them (a clock-sized battery % leaves little room)
        val tags = buildList {
            if (dash.source == Dash.Source.SIM) add("SIM")
            if (phoneBattery && dash.lowPower) add("L/P")
        }
        if (tags.isNotEmpty()) {
            val clockLeft = clockLeftRaw - barsW - W * 0.02f
            labels.textSize = H * 0.018f
            val tw = tags.maxOf { labels.measureText(it) } + W * 0.03f
            if (chipX + tw <= clockLeft) {
                val th = H * 0.019f
                val gapT = H * 0.004f
                val total = tags.size * th + (tags.size - 1) * gapT
                var y = base + H * 0.008f - H * 0.0215f - total / 2f     // centred on the clock digits
                for (tag in tags) {
                    rect.set(chipX, y, chipX + tw, y + th)
                    if (tag == "SIM") {                                   // made-up data: filled orange
                        fill.color = orange
                        c.drawRoundRect(rect, H * 0.005f, H * 0.005f, fill)
                        labels.color = Color.BLACK
                    } else {                                              // L/Power: outline, fewer lit pixels
                        stroke.color = text
                        stroke.strokeWidth = 2.5f
                        c.drawRoundRect(rect, H * 0.005f, H * 0.005f, stroke)
                        labels.color = text
                    }
                    labels.textAlign = Paint.Align.CENTER
                    c.drawText(tag, chipX + tw / 2f, y + th / 2f + labels.textSize * 0.36f, labels)
                    labels.textAlign = Paint.Align.LEFT
                    y += th + gapT
                }
            }
        }
        labels.isFakeBoldText = false

        if (centre != null) {
            drawPump(c, W * 0.40f, base - H * 0.016f, H * 0.026f, centreCol)
            digits.textAlign = Paint.Align.LEFT
            digits.textSize = H * 0.030f
            digits.color = centreCol
            c.drawText(centre, W * 0.40f + H * 0.030f, base, digits)
        }

        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * HEADER_DIGITS
        digits.color = text
        c.drawText(clockText(), W * 0.94f, base + H * HEADER_BASE_DROP, digits)

        fill.shader = LinearGradient(W * 0.04f, 0f, W * 0.96f, 0f,
            intArrayOf(Color.TRANSPARENT, orange, orange, Color.TRANSPARENT),
            floatArrayOf(0f, 0.15f, 0.85f, 1f), Shader.TileMode.CLAMP)
        // The orange rule sits about 1 mm higher, centred in the gap under the raised header text.
        val ruleY = H * 0.074f - 1f / 25.4f * resources.displayMetrics.ydpi
        c.drawRect(W * 0.04f, ruleY, W * 0.96f, ruleY + 4f, fill)
        fill.shader = null
    }

    // ---- mobile coverage (main page header) ----
    // Level 0..4 bars, or -1 for no service (no SIM, out of range, flight mode). Fed by a signal-strength
    // listener, which delivers the level with no telephony permission (polling getSignalStrength() would
    // need READ_PHONE_STATE). Works whether or not MotoNav is running, so the dash shows coverage on its own.
    private var cellLevel = -1
    private val telephony by lazy {
        runCatching { context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager }.getOrNull()
    }
    private var cellCallback: Any? = null

    private fun setCellLevel(s: android.telephony.SignalStrength?) {
        val tm = telephony
        cellLevel = if (tm == null || s == null || tm.simState != android.telephony.TelephonyManager.SIM_STATE_READY) -1
            else s.level.coerceIn(0, 4)
    }

    private fun registerCell() {
        val tm = telephony ?: return
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val cb = object : android.telephony.TelephonyCallback(), android.telephony.TelephonyCallback.SignalStrengthsListener {
                override fun onSignalStrengthsChanged(s: android.telephony.SignalStrength) = setCellLevel(s)
            }
            cellCallback = cb
            runCatching { tm.registerTelephonyCallback(context.mainExecutor, cb) }
        } else {
            @Suppress("DEPRECATION")
            val l = object : android.telephony.PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onSignalStrengthsChanged(s: android.telephony.SignalStrength) = setCellLevel(s)
            }
            cellCallback = l
            @Suppress("DEPRECATION")
            runCatching { tm.listen(l, android.telephony.PhoneStateListener.LISTEN_SIGNAL_STRENGTHS) }
        }
    }

    private fun unregisterCell() {
        val tm = telephony ?: return
        val cb = cellCallback ?: return
        if (android.os.Build.VERSION.SDK_INT >= 31 && cb is android.telephony.TelephonyCallback) {
            runCatching { tm.unregisterTelephonyCallback(cb) }
        } else if (cb is android.telephony.PhoneStateListener) {
            @Suppress("DEPRECATION")
            runCatching { tm.listen(cb, android.telephony.PhoneStateListener.LISTEN_NONE) }
        }
        cellCallback = null
    }

    /** Four ascending coverage bars with their right edge at [rightX], centred on the clock digits.
     *  Returns the total width used, including a trailing gap, so the header can keep clear of it. */
    private fun drawSignalBars(c: Canvas, rightX: Float, base: Float): Float {
        val n = 4
        val bw = W * 0.011f
        val gap = W * 0.006f
        val totalW = n * bw + (n - 1) * gap
        val maxH = H * 0.028f
        val bottom = base - H * 0.0133f + maxH / 2f     // centred on the clock, like the battery
        val left0 = rightX - totalW
        for (i in 0 until n) {
            val h = maxH * (0.45f + 0.183f * i)         // 45%, 63%, 82%, 100%
            val x = left0 + i * (bw + gap)
            rect.set(x, bottom - h, x + bw, bottom)
            if (cellLevel >= 1 && i < cellLevel) {
                fill.color = text
                c.drawRoundRect(rect, bw * 0.3f, bw * 0.3f, fill)
            } else {
                stroke.color = faint
                stroke.strokeWidth = 2f
                c.drawRoundRect(rect, bw * 0.3f, bw * 0.3f, stroke)
            }
        }
        if (cellLevel < 0) {                            // no service: a thin slash across the bars
            stroke.color = label
            stroke.strokeWidth = 2.5f
            c.drawLine(left0, bottom, rightX, bottom - maxH, stroke)
        }
        return totalW + W * 0.02f
    }

    // ---- phone battery (main page header) ----
    private var phoneBattPct = -1
    private var phoneCharging = false
    private var phoneBattReadMs = 0L

    /** The phone's own battery, read from the sticky broadcast at most every 10 s. */
    private fun readPhoneBattery() {
        val now = SystemClock.elapsedRealtime()
        if (phoneBattReadMs != 0L && now - phoneBattReadMs < 10_000) return
        phoneBattReadMs = now
        val b = runCatching { context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)) }.getOrNull() ?: return
        val level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
        phoneBattPct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        phoneCharging = b.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    /** Battery bar and % at [x], text baseline [base]. Returns the width it took. */
    private fun drawPhoneBattery(c: Canvas, x: Float, base: Float): Float {
        readPhoneBattery()
        val pct = phoneBattPct
        // sized to sit beside the clock-sized %: centred on the digits (clock baseline is base + 0.008 H)
        val bw = W * 0.08f    // 20% smaller with the header digits (Damien, 2026-12-13)
        val bh = H * 0.024f
        val top = base - H * 0.0133f - bh / 2f
        val col = when {
            pct < 0 -> label
            pct <= 15 -> if (phoneCharging || flashOn()) red else faint
            pct <= 30 -> amber
            else -> sage
        }
        // body, fill and nub
        rect.set(x, top, x + bw, top + bh)
        stroke.color = label
        stroke.strokeWidth = 2.5f
        c.drawRoundRect(rect, bh * 0.2f, bh * 0.2f, stroke)
        if (pct > 0) {
            val inset = 4f
            rect.set(x + inset, top + inset, x + inset + (bw - 2 * inset) * pct / 100f, top + bh - inset)
            fill.color = col
            c.drawRect(rect, fill)
        }
        fill.color = label
        c.drawRect(x + bw, top + bh * 0.3f, x + bw + W * 0.008f, top + bh * 0.7f, fill)
        // Charging: a lightning bolt in the battery, like iOS (instead of a + after the %)
        if (phoneCharging) drawBolt(c, x + bw / 2f, top + bh / 2f, bh * 0.82f)
        // % (with a + while charging), the same font, size and baseline as the clock
        digits.textAlign = Paint.Align.LEFT
        digits.textSize = H * HEADER_DIGITS
        digits.color = if (pct in 0..15 && !phoneCharging) col else text
        val s = if (pct < 0) "--%" else "$pct%"
        val tx = x + bw + W * 0.030f
        c.drawText(s, tx, base + H * HEADER_BASE_DROP, digits)
        return tx - x + digits.measureText(s)
    }

    /** A lightning bolt centred on [cx], [cy], [h] tall: a dark body with a light edge, so it stays
     *  visible on the light (green/amber) battery fill while charging (Damien, 2026-12-26). */
    private fun drawBolt(c: Canvas, cx: Float, cy: Float, h: Float) {
        val w = h * 0.62f
        val p = android.graphics.Path().apply {
            moveTo(cx + w * 0.10f, cy - h / 2f)
            lineTo(cx - w * 0.42f, cy + h * 0.06f)
            lineTo(cx - w * 0.02f, cy + h * 0.06f)
            lineTo(cx - w * 0.12f, cy + h / 2f)
            lineTo(cx + w * 0.42f, cy - h * 0.08f)
            lineTo(cx + w * 0.02f, cy - h * 0.08f)
            close()
        }
        // Light halo first (so the dark bolt still reads over the dark, unfilled part of the battery),
        // then a near-black body on top.
        stroke.color = Color.WHITE
        stroke.strokeWidth = 3f
        c.drawPath(p, stroke)
        fill.color = Color.rgb(20, 22, 24)
        c.drawPath(p, fill)
    }

    /** Main page: the throttle map (MAP 1 / MAP 2), under the throttle bar. */
    private fun drawThrottleMap(c: Canvas) {
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.026f
        labels.isFakeBoldText = true
        labels.color = canCol(orange)
        c.drawText(if (!dash.canOk) "MAP -" else if (t.has(Telem.FLAG_MAP2)) "MAP 2" else "MAP 1", W * 0.42f, H * 0.725f, labels)
        labels.isFakeBoldText = false
    }

    /** A value tile: small grey label, big white value, small unit. */
    private fun drawTile(c: Canvas, x: Float, y: Float, w: Float, h: Float, name: String, value: String, unit: String = "", col: Int = text) {
        rect.set(x, y, x + w, y + h)
        fill.color = panel
        c.drawRoundRect(rect, h * 0.10f, h * 0.10f, fill)
        stroke.color = Color.argb(90, 120, 140, 145)
        stroke.strokeWidth = 2f
        c.drawRoundRect(rect, h * 0.10f, h * 0.10f, stroke)
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = h * 0.17f
        labels.color = label
        c.drawText(name, x + w * 0.07f, y + h * 0.27f, labels)
        digits.textAlign = Paint.Align.LEFT
        digits.textSize = h * 0.46f
        digits.color = col
        val vx = x + w * 0.07f
        val vy = y + h * 0.80f
        c.drawText(value, vx, vy, digits)
        if (unit.isNotEmpty()) {
            val vw = digits.measureText(value)
            labels.textSize = h * 0.18f
            labels.color = label
            c.drawText(unit, vx + vw + w * 0.03f, vy, labels)
        }
    }

    /**
     * Ultra-fine continuous gauge. The track carries the colour scale end to end (dim), the
     * filled part shows it at full strength, and a white needle marks the value.
     */
    private fun drawFineBar(c: Canvas, left: Float, right: Float, y: Float, bh: Float, frac: Float?,
                            cols: IntArray, stops: FloatArray) {
        val shader = LinearGradient(left, 0f, right, 0f, cols, stops, Shader.TileMode.CLAMP)
        val r = bh / 2f
        rect.set(left, y, right, y + bh)
        fill.shader = shader
        fill.alpha = 60
        c.drawRoundRect(rect, r, r, fill)
        fill.alpha = 255
        // quarter ticks under the track
        stroke.color = segOffEdge
        stroke.strokeWidth = 2f
        for (q in 0..4) {
            val x = left + (right - left) * q / 4f
            c.drawLine(x, y + bh + H * 0.003f, x, y + bh + H * 0.007f, stroke)
        }
        if (frac != null) {
            val f = frac.coerceIn(0f, 1f)
            val x = left + (right - left) * f
            if (f > 0f) {
                rect.set(left, y, x, y + bh)
                c.drawRoundRect(rect, r, r, fill)
            }
            fill.shader = null
            fill.color = text
            rect.set(x - 3f, y - bh * 0.9f, x + 3f, y + bh * 1.9f)
            c.drawRoundRect(rect, 3f, 3f, fill)
        }
        fill.shader = null
    }

    /**
     * Red, amber, green in thirds of the tank, fading smoothly into each other:
     * each colour is pure in the middle of its third, so the blends are
     * half-and-half right on the 1/3 and 2/3 boundaries.
     */
    private fun fuelBar(c: Canvas, left: Float, right: Float, y: Float, bh: Float) {
        val f = dash.fuel
        drawFineBar(c, left, right, y, bh, f.litres / f.capacity,
            intArrayOf(red, red, amber, green, green),
            floatArrayOf(0f, 1f / 6f, 0.5f, 5f / 6f, 1f))
    }

    /**
     * 40 to 142 °C, fading blue while cold, amber when warm and while the fan cycles,
     * up to the fan's ceiling at 2/3 of the bar; red for the last third, where
     * the fan isn't coping.
     */
    private fun coolantBar(c: Canvas, left: Float, right: Float, y: Float, bh: Float, coolC: Float?) {
        val lo = DashConfig.COOLANT_SCALE_MIN_C
        val span = DashConfig.COOLANT_SCALE_MAX_C - lo
        fun at(cDeg: Float) = ((cDeg - lo) / span).coerceIn(0f, 1f)
        val redAt = DashConfig.COOLANT_RED_FRACTION
        // amber fades into red across the 2/3 mark: half-and-half at COOLANT_RED_C,
        // pure red a little beyond it
        drawFineBar(c, left, right, y, bh, coolC?.let { at(it) },
            intArrayOf(blue, blue, amber, amber, red, red),
            floatArrayOf(0f, at(DashConfig.COOLANT_COLD_C) * 0.85f, at(DashConfig.COOLANT_COLD_C + 15f),
                redAt - 0.05f, redAt + 0.05f, 1f))
    }

    private fun f0(v: Float) = String.format(Locale.US, "%.0f", v)
    private fun f1(v: Float) = String.format(Locale.US, "%.1f", v)
    private fun hm(seconds: Float): String {
        val m = (seconds / 60).toInt()
        return String.format(Locale.US, "%d:%02d", m / 60, m % 60)
    }

    private fun rangeColour(): Int {
        return when (dash.fuel.warn) {
            FuelModel.Warn.FLASH -> if (flashOn()) red else faint
            FuelModel.Warn.RED -> red
            FuelModel.Warn.AMBER -> amber
            FuelModel.Warn.NONE -> text
        }
    }

    // ================================================================== Main
    private fun drawMain(c: Canvas) {
        drawHeader(c, "", phoneBattery = true)
        drawTacho(c)
        drawChips(c)
        drawGear(c)
        drawCoolantGauge(c)
        drawFuelGauge(c)
        drawBattery(c)
        if (dash.showThrottle) drawThrottle(c)
        drawThrottleMap(c)
        drawSpeed(c)
        drawNavRow(c)
    }

    private fun drawTacho(c: Canvas) {
        val w = W; val h = H
        val x0 = w * 0.07f
        val top = h * 0.115f
        val bottom = h * 0.66f
        val wBottom = w * 0.075f
        val wTop = w * 0.17f
        val segs = DashConfig.RPM_MAX / 1000
        val gap = h * 0.005f
        val segH = (bottom - top - gap * (segs - 1)) / segs
        val rpmToY = { rpm: Float -> bottom - (bottom - top) * (rpm / DashConfig.RPM_MAX).coerceIn(0f, 1f) }
        val widthAt = { y: Float -> wBottom + (wTop - wBottom) * ((bottom - y) / (bottom - top)) }
        val logic = dash.logic
        val flashUp = logic.shiftUp && shiftFlashOn()
        val flashDown = logic.shiftDown && shiftFlashOn()
        val litY = if (dash.canOk) rpmToY(logic.tachoRpm) else bottom

        if (dash.canOk && (flashUp || flashDown)) {
            fill.color = if (flashDown) Color.argb(110, 30, 70, 200) else Color.argb(120, 200, 20, 20)
            rect.set(x0 - w * 0.03f, top - h * 0.01f, x0 + wTop + w * 0.03f, bottom + h * 0.01f)
            c.drawRoundRect(rect, w * 0.02f, w * 0.02f, fill)
        }
        stroke.strokeWidth = 3f
        for (i in 0 until segs) {
            val sb = bottom - i * (segH + gap)
            val st = sb - segH
            path.reset()
            path.moveTo(x0, sb); path.lineTo(x0 + widthAt(sb), sb); path.lineTo(x0 + widthAt(st), st); path.lineTo(x0, st); path.close()
            val segRpm = (i + 0.5f) * 1000f
            val (onCol, offCol) = when {
                segRpm >= DashConfig.SHIFT_RPM -> red to redOff
                segRpm >= DashConfig.RPM_AMBER -> amber to amberOff
                else -> blue to blueOff
            }
            fill.color = offCol
            c.drawPath(path, fill)
            if (litY < sb) {
                c.save()
                c.clipRect(x0 - 2f, max(litY, st), x0 + wTop + 2f, sb)
                fill.color = if (flashUp || flashDown) Color.WHITE else onCol
                c.drawPath(path, fill)
                c.restore()
            }
            stroke.color = if (litY < sb) blueEdge else segOffEdge
            c.drawPath(path, stroke)
        }
        if (dash.canOk && DashConfig.TACHO_PEAK_HOLD_MS > 0 && logic.peakRpm > logic.tachoRpm + 150) {
            val py = rpmToY(logic.peakRpm)
            stroke.color = orange
            stroke.strokeWidth = 7f
            c.drawLine(x0 - 6f, py, x0 + widthAt(py) + 10f, py, stroke)
        }
        digits.textAlign = Paint.Align.LEFT
        digits.textSize = h * 0.050f
        for (k in 0..segs) {
            val y = rpmToY(k * 1000f)
            digits.color = if (k * 1000 >= DashConfig.SHIFT_RPM) red else label
            c.drawText(k.toString(), x0 + widthAt(y) + w * 0.025f, y + digits.textSize * 0.35f, digits)
        }
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = h * 0.016f
        labels.color = label
        c.drawText("x1000 r/min", x0, top - h * 0.012f, labels)
        digits.textSize = h * 0.050f
        digits.color = canCol(text)
        c.drawText(if (dash.canOk) t.rpm.toString() else "----", x0, bottom + h * 0.063f, digits)
        labels.textSize = h * 0.017f
        labels.color = label
        c.drawText("r/min", x0, bottom + h * 0.080f, labels)
    }

    private fun drawChips(c: Canvas) {
        val chips = listOf(
            Triple("CLUTCH", dash.canOk && t.has(Telem.FLAG_CLUTCH_IN), false),
            // no STAND chip: this bike's side stand switch is bypassed, so it always reads up
            Triple("KILL", dash.canOk && !t.has(Telem.FLAG_KILL_RUN), true),
            Triple("CAN", alive && t.has(Telem.FLAG_CAN_OK), false),
        )
        val left = W * 0.42f
        val right = W * 0.94f
        val gap = W * 0.015f
        val cw = (right - left - gap * (chips.size - 1)) / chips.size
        val top = H * 0.095f
        val ch = H * 0.026f
        labels.textAlign = Paint.Align.CENTER
        labels.isFakeBoldText = true
        labels.textSize = ch * 0.62f
        val widest = chips.maxOf { labels.measureText(it.first) }
        if (widest > cw * 0.86f) labels.textSize *= cw * 0.86f / widest
        stroke.strokeWidth = 2.5f
        for ((i, chip) in chips.withIndex()) {
            val x = left + i * (cw + gap)
            rect.set(x, top, x + cw, top + ch)
            if (chip.second) {
                fill.color = if (chip.third) amber else text
                c.drawRoundRect(rect, ch * 0.2f, ch * 0.2f, fill)
                labels.color = Color.BLACK
            } else {
                stroke.color = faint
                c.drawRoundRect(rect, ch * 0.2f, ch * 0.2f, stroke)
                labels.color = faint
            }
            c.drawText(chip.first, x + cw / 2f, top + ch * 0.72f, labels)
        }
        labels.isFakeBoldText = false
    }

    private fun drawGear(c: Canvas) {
        val size = min(W * 0.30f, H * 0.142f)      // held to the height too, so it never reaches the coolant row
        val right = W * 0.94f
        val top = H * 0.145f
        rect.set(right - size, top, right, top + size * 1.12f)
        fill.color = gearBlock
        c.drawRoundRect(rect, size * 0.08f, size * 0.08f, fill)
        stroke.color = Color.rgb(90, 104, 108)
        stroke.strokeWidth = 3f
        c.drawRoundRect(rect, size * 0.08f, size * 0.08f, stroke)
        val g = when { !dash.canOk || t.gear == Telem.GEAR_UNKNOWN -> "-"; t.gear == 0 -> "N"; else -> t.gear.toString() }
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = size
        digits.color = canCol(if (g == "N") green else yellow)
        c.drawText(g, rect.centerX(), rect.centerY() + digits.textSize * 0.36f, digits)
        labels.textAlign = Paint.Align.RIGHT
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("GEAR", rect.left - W * 0.02f, rect.bottom - H * 0.005f, labels)
        val ax = rect.left - W * 0.08f
        if (dash.canOk && dash.logic.shiftUp) drawArrow(c, ax, rect.top + rect.height() * 0.30f, W * 0.045f, true, red)
        if (dash.canOk && dash.logic.shiftDown) drawArrow(c, ax, rect.top + rect.height() * 0.62f, W * 0.045f, false, blue)
    }

    /** Main page: the coolant, fuel and battery icons share this centre line. */
    private val iconCx get() = W * 0.435f

    private fun drawCoolantGauge(c: Canvas) {
        val left = W * 0.50f
        val right = W * 0.94f
        val y = H * 0.370f
        val bh = H * 0.016f
        val coolC = if (dash.canOk) t.coolantC else null
        val col = canCol(mainColour(dash.logic.coolant))
        // icon on the shared centre line, level with the middle of its bar
        val ts = H * 0.034f
        drawThermometer(c, iconCx - ts * 0.59f, y + bh * 0.5f, ts, col)
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.042f
        digits.color = if (coolC == null) faint else col
        c.drawText(coolC?.let { "${f0(it)}°C" } ?: "--°C", right, y - H * 0.020f, digits)
        coolantBar(c, left, right, y + bh * 0.1f, bh * 0.8f, coolC)
        // radiator fan: spinning cyan fan at the left end, level with the reading
        if (dash.canOk && dash.logic.fanOn) drawFan(c, left + ts * 0.5f, y - H * 0.034f, ts * 0.55f, cyan)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("C", left, y + bh + H * 0.020f, labels)
        c.drawText("H", right, y + bh + H * 0.020f, labels)
    }

    /** Fuel level and range, E to F, like the coolant gauge above it. */
    private fun drawFuelGauge(c: Canvas) {
        val f = dash.fuel
        val left = W * 0.50f
        val right = W * 0.94f
        val y = H * 0.487f
        val bh = H * 0.016f
        val rc = rangeColour()
        val ps = H * 0.032f
        drawPump(c, iconCx - ps * 0.42f, y + bh * 0.5f, ps, rc)
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.042f
        digits.color = rc
        val range = "${f0(f.rangeKm)} km"
        c.drawText(range, right, y - H * 0.020f, digits)
        val rw = digits.measureText(range)
        digits.textSize = H * 0.026f
        digits.color = if (rc == text) text else label
        c.drawText("${f1(f.litres)} L", right - rw - W * 0.04f, y - H * 0.020f, digits)
        fuelBar(c, left, right, y + bh * 0.1f, bh * 0.8f)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("E", left, y + bh + H * 0.020f, labels)
        c.drawText("F", right, y + bh + H * 0.020f, labels)
    }

    private fun drawBattery(c: Canvas) {
        val y = H * 0.575f
        val bs = H * 0.030f
        drawBatteryIcon(c, iconCx - bs * 0.65f, y, bs, mainColour(dash.logic.battery))
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.042f
        digits.color = text
        c.drawText(if (dash.vbatShown > 0) "${f1(dash.vbatShown)} V" else "--.- V", W * 0.94f, y + H * 0.012f, digits)
    }

    private fun drawThrottle(c: Canvas) {
        val left = W * 0.42f
        val right = W * 0.94f
        val y = H * 0.665f
        val bh = H * 0.022f
        val pct = if (dash.canOk) t.throttle * 100f / 255f else 0f
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.018f
        labels.color = label
        c.drawText("THROTTLE", left, y - H * 0.020f, labels)
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.042f
        digits.color = canCol(text)
        c.drawText(if (dash.canOk) "${f0(pct)}%" else "--%", right, y - H * 0.016f, digits)
        rect.set(left, y, right, y + bh)
        fill.color = segOff
        c.drawRoundRect(rect, bh * 0.3f, bh * 0.3f, fill)
        if (pct > 0.5f) {
            rect.set(left, y, left + (right - left) * pct / 100f, y + bh)
            fill.color = sage
            c.drawRoundRect(rect, bh * 0.3f, bh * 0.3f, fill)
        }
        rect.set(left, y, right, y + bh)
        stroke.color = segOffEdge
        stroke.strokeWidth = 2f
        c.drawRoundRect(rect, bh * 0.3f, bh * 0.3f, stroke)
        for (q in 1..3) {
            val x = left + (right - left) * q / 4f
            c.drawLine(x, y + bh, x, y + bh + H * 0.006f, stroke)
        }
    }

    private fun drawSpeed(c: Canvas) {
        stroke.color = faint
        stroke.strokeWidth = 2f
        c.drawLine(W * 0.06f, H * 0.745f, W * 0.94f, H * 0.745f, stroke)
        val spd = dash.logic.speedKmh
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.155f
        digits.color = if (dash.logic.speedFromGps) text else canCol(text)      // wheel speed comes from CAN
        val baseY = H * 0.885f
        val right = W * 0.80f
        val spdText = spd?.let { f0(it) } ?: "--"
        c.drawText(spdText, right, baseY, digits)
        // posted speed limit (OpenStreetMap), left of the speed, only when the road has one
        dash.limitKmh?.let { lim ->
            val room = right - digits.measureText(spdText) - W * 0.03f - W * 0.06f
            val d = minOf(H * 0.095f, room)
            if (d > H * 0.045f) drawLimitSign(c, W * 0.06f + d / 2f, baseY - digits.textSize * 0.36f, d, lim)
        }
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.026f
        labels.color = text
        c.drawText("km/h", right + W * 0.02f, baseY, labels)
        if (dash.logic.speedFromGps) {
            labels.textSize = H * 0.016f
            labels.color = label
            c.drawText("GPS", right + W * 0.02f, baseY - H * 0.040f, labels)
        }
    }

    /** Bottom row: the next turn from MotoNav while it navigates a route, otherwise empty.
     *  Arrow and distance fill the row's height; the instruction sits to the right, on up to two lines. */
    private fun drawNavRow(c: Canvas) {
        val st = dash.route?.step ?: return
        stroke.color = faint
        stroke.strokeWidth = 2f
        c.drawLine(W * 0.06f, H * 0.904f, W * 0.94f, H * 0.904f, stroke)
        val top = H * 0.910f
        val bottom = minOf(H * 0.978f, H - bottomGestureInset() - H * 0.006f)   // clear of the gesture bar
        val rowH = bottom - top
        val col = when { st.arrived -> green; st.offRoute -> amber; else -> text }
        drawTurnArrow(c, W * 0.05f, top, rowH, st.type, col)
        var x = W * 0.05f + rowH + W * 0.025f

        // distance: number as tall as the row, unit small beside it
        if (!st.arrived) {
            val d = RouteGuide.formatDist(st.distM)
            val num = d.substringBefore(' ')
            val unit = d.substringAfter(' ', "")
            digits.textAlign = Paint.Align.LEFT
            digits.textSize = rowH / 0.72f              // cap height = row height
            digits.color = col
            c.drawText(num, x, bottom, digits)
            x += digits.measureText(num) + W * 0.012f
            labels.textAlign = Paint.Align.LEFT
            labels.textSize = H * 0.024f
            labels.color = col
            c.drawText(unit, x, bottom, labels)
            x += labels.measureText(unit) + W * 0.035f
        }

        // instruction: smaller, to the right, wrapped over up to two lines, centred in the row
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.030f      // 50% bigger than 0.020 (Damien, 2026-12-13)
        labels.color = col
        val room = W * 0.95f - x
        val lines = wrap(if (st.arrived) "Arrived" else st.instruction, room, 2)
        val lineH = labels.textSize * 1.18f
        // Centred between the divider and the bottom edge (gesture bar), so two lines clear the divider.
        // Only a nav bar that's showing right now counts (the dash hides it).
        val navNow = if (android.os.Build.VERSION.SDK_INT >= 30)
            rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0 else 0
        val mid = (H * 0.904f + H - navNow) / 2f
        var y = mid - lineH * (lines.size - 1) / 2f + labels.textSize * 0.36f
        for (l in lines) { c.drawText(l, x, y, labels); y += lineH }
    }

    /** Splits text into at most [max] lines that fit [width] with the current label paint; "…" if cut. */
    private fun wrap(text: String, width: Float, max: Int): List<String> {
        val out = ArrayList<String>()
        var rest = text.trim()
        while (rest.isNotEmpty() && out.size < max) {
            if (labels.measureText(rest) <= width) { out += rest; rest = ""; break }
            var cut = rest.length
            while (cut > 1 && labels.measureText(rest, 0, cut) > width) cut--
            val space = rest.lastIndexOf(' ', cut)
            if (space > 0) cut = space
            out += rest.substring(0, cut).trimEnd()
            rest = rest.substring(cut).trimStart()
        }
        if (rest.isNotEmpty() && out.isNotEmpty()) {
            var last = out.removeAt(out.size - 1)
            while (last.length > 1 && labels.measureText("$last…") > width) last = last.dropLast(1)
            out += last.trimEnd() + "…"
        }
        return out
    }

    /** Turn arrow in an s-by-s box at (x, y), the same shapes as MotoNav's (Valhalla manoeuvre types). */
    private fun drawTurnArrow(c: Canvas, x: Float, y: Float, s: Float, type: Int, col: Int) {
        stroke.color = col
        stroke.strokeWidth = s * 0.13f
        fill.color = col
        if (type == 4 || type == 5 || type == 6) {             // destination: a target
            c.drawCircle(x + s / 2, y + s / 2, s * 0.32f, stroke)
            c.drawCircle(x + s / 2, y + s / 2, s * 0.12f, fill)
            return
        }
        if (type == 12 || type == 13) {                         // U-turn: up, over, down
            val l = x + s * 0.3f; val r = x + s * 0.7f
            val (a, b) = if (type == 12) l to r else r to l
            c.drawLine(a, y + s * 0.85f, a, y + s * 0.35f, stroke)
            rect.set(l, y + s * 0.15f, r, y + s * 0.55f)
            c.drawArc(rect, 180f, 180f, false, stroke)
            c.drawLine(b, y + s * 0.35f, b, y + s * 0.6f, stroke)
            path.reset()
            path.moveTo(b - s * 0.14f, y + s * 0.55f); path.lineTo(b + s * 0.14f, y + s * 0.55f); path.lineTo(b, y + s * 0.78f); path.close()
            c.drawPath(path, fill)
            return
        }
        val angle = when (type) {
            9, 18, 20, 23, 37 -> 45f      // slight right, ramp/exit/stay right, merge right
            10, 2 -> 90f                  // right
            11 -> 135f                    // sharp right
            14 -> -135f                   // sharp left
            15, 3 -> -90f                 // left
            16, 19, 21, 24, 38 -> -45f    // slight left, ramp/exit/stay left, merge left
            else -> 0f
        }
        c.save()
        c.rotate(angle, x + s / 2, y + s / 2)
        c.drawLine(x + s / 2, y + s * 0.9f, x + s / 2, y + s * 0.3f, stroke)
        path.reset()
        path.moveTo(x + s / 2, y + s * 0.08f); path.lineTo(x + s * 0.78f, y + s * 0.4f); path.lineTo(x + s * 0.22f, y + s * 0.4f); path.close()
        c.drawPath(path, fill)
        c.restore()
    }

    // ================================================================== Split-screen strip
    // The ESP32 dash's main screen, laid out for the bottom 30% under a map app:
    // horizontal tacho with the rpm above its short end, then gear | coolant or battery
    // over the clock | road speed. Same colours as the full dash.
    private fun drawCompact(c: Canvas) {
        val logic = dash.logic
        val live = alive
        val flashUp = logic.shiftUp && shiftFlashOn()
        val flashDown = logic.shiftDown && shiftFlashOn()

        // ---- orange rule along the top edge, under the divider ----
        fill.shader = LinearGradient(W * 0.02f, 0f, W * 0.98f, 0f,
            intArrayOf(Color.TRANSPARENT, orange, orange, Color.TRANSPARENT),
            floatArrayOf(0f, 0.15f, 0.85f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(W * 0.02f, 0f, W * 0.98f, 4f, fill)
        fill.shader = null

        // ---- tacho: segments grow taller towards the redline ----
        val left = W * 0.03f
        val right = W * 0.97f
        val barBottom = H * 0.36f
        val barTop = H * 0.05f
        val segs = 36
        val gap = W * 0.004f
        val segW = (right - left - gap * (segs - 1)) / segs
        if (dash.canOk && (flashUp || flashDown)) {
            fill.color = if (flashDown) Color.argb(110, 30, 70, 200) else Color.argb(120, 200, 20, 20)
            rect.set(left - W * 0.01f, barTop - H * 0.02f, right + W * 0.01f, barBottom + H * 0.02f)
            c.drawRoundRect(rect, W * 0.01f, W * 0.01f, fill)
        }
        val litF = if (dash.canOk) logic.tachoRpm / DashConfig.RPM_MAX * segs else 0f
        for (i in 0 until segs) {
            val sx = left + i * (segW + gap)
            val segRpm = (i + 1) * DashConfig.RPM_MAX.toFloat() / segs
            val (onCol, offCol) = when {
                segRpm > DashConfig.SHIFT_RPM -> red to redOff
                segRpm > DashConfig.RPM_AMBER -> amber to amberOff
                else -> blue to blueOff
            }
            val tq = i.toFloat() / (segs - 1)
            val sh = (barBottom - barTop) * (0.14f + 0.86f * tq * tq)
            fill.color = offCol
            c.drawRect(sx, barBottom - sh, sx + segW, barBottom, fill)
            val litFrac = (litF - i).coerceIn(0f, 1f)
            if (litFrac > 0.05f) {
                fill.color = if (flashUp || flashDown) Color.WHITE else onCol
                c.drawRect(sx, barBottom - sh * litFrac, sx + segW, barBottom, fill)
            }
        }
        if (dash.canOk && DashConfig.TACHO_PEAK_HOLD_MS > 0 && logic.peakRpm > logic.tachoRpm + 150) {
            val px = left + (right - left) * (logic.peakRpm / DashConfig.RPM_MAX).coerceIn(0f, 1f)
            fill.color = orange
            c.drawRect(px - 3f, barTop, px + 3f, barBottom, fill)
        }
        // scale 1..9, shift point in red
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = H * 0.075f
        for (k in 1..DashConfig.RPM_MAX / 1000) {
            val x = left + (right - left) * k * 1000f / DashConfig.RPM_MAX
            digits.color = if (k * 1000 >= DashConfig.SHIFT_RPM) red else label
            c.drawText(k.toString(), min(x, right - digits.textSize * 0.3f), barBottom + H * 0.085f, digits)
        }
        stroke.color = red
        stroke.strokeWidth = 4f
        val shx = left + (right - left) * DashConfig.SHIFT_RPM / DashConfig.RPM_MAX
        c.drawLine(shx, barBottom + H * 0.01f, shx, barBottom + H * 0.035f, stroke)
        // rpm digits over the short end of the bar
        digits.textAlign = Paint.Align.LEFT
        digits.textSize = H * 0.23f
        digits.color = canCol(text)
        val rpmBase = barTop + H * 0.20f                 // clear of the short segments under it
        c.drawText(if (dash.canOk) t.rpm.toString() else "----", left, rpmBase, digits)
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.055f
        labels.color = label
        c.drawText("r/min", left + digits.measureText("8888") + W * 0.015f, rpmBase, labels)

        // ---- panels: gear | coolant or battery over the clock | speed ----
        val top = H * 0.50f
        val bottom = H * 0.97f
        val pg = W * 0.015f
        val gearR = W * 0.28f
        val midR = gearR + pg + W * 0.30f
        drawCompactGear(c, W * 0.03f, top, gearR, bottom)
        val rowH = (bottom - top - pg) / 2f
        val x1 = gearR + pg
        if (logic.coolant == Level.BAD || logic.battery == Level.BAD) {
            drawCompactValue(c, x1, top, midR, top + rowH, true)
            drawCompactValue(c, x1, bottom - rowH, midR, bottom, false)
        } else {
            val coolantTurn = ((SystemClock.elapsedRealtime() / DashConfig.VALUE_CYCLE_MS) % 2 == 0L) != dash.compactSwap
            drawCompactValue(c, x1, top, midR, top + rowH, coolantTurn)
            panel(c, x1, bottom - rowH, midR, bottom)
            digits.textAlign = Paint.Align.CENTER
            compactRowText(rowH, midR - x1, "88:88")
            digits.color = text
            c.drawText(clockText(), (x1 + midR) / 2f, bottom - rowH / 2f + digits.textSize * 0.36f, digits)
        }
        val sx0 = midR + pg
        val sx1 = W * 0.97f
        panel(c, sx0, top, sx1, bottom)
        val ph = bottom - top
        // radiator fan, top-left of the speed panel (always on screen, unlike
        // the coolant value which takes turns with the battery)
        if (dash.canOk && logic.fanOn) drawFan(c, sx0 + ph * 0.13f, top + ph * 0.13f, ph * 0.09f, cyan)
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = ph * 0.78f
        val spdText = logic.speedKmh?.let { f0(it) } ?: "--"
        // posted speed limit: a sign on the left of the panel, below the fan icon, when known
        val lim = dash.limitKmh
        val signD = ph * 0.62f
        val spdRoom = (sx1 - sx0) - W * 0.05f - (if (lim != null) signD + W * 0.02f else 0f)
        val spdW = digits.measureText("888")
        if (spdW > spdRoom) digits.textSize *= spdRoom / spdW
        digits.color = if (logic.speedFromGps) text else canCol(text)
        c.drawText(spdText, sx1 - W * 0.025f, (top + bottom) / 2f + digits.textSize * 0.36f, digits)
        if (lim != null) drawLimitSign(c, sx0 + W * 0.02f + signD / 2f, top + ph * 0.56f, signD, lim)

        // touch: speed panel = other map app, no label (swipe left/right does the same; swipe up for the full dash)
        buttons.add(Btn(RectF(sx0, top, sx1, bottom)) { dash.swapMapApp() })

        if (!live) drawNoLink(c, "NO LINK", H * 0.21f, H * 0.24f)
        else if (!dash.canOk) drawNoLink(c, "NO CAN DATA", H * 0.21f, H * 0.24f)
    }

    private fun smallChip(c: Canvas, x: Float, y: Float, h: Float, s: String, alignRight: Boolean = false) {
        labels.textAlign = Paint.Align.LEFT
        labels.isFakeBoldText = true
        labels.textSize = h * 0.62f
        val w = labels.measureText(s) + h * 0.8f
        val l = if (alignRight) x - w else x
        rect.set(l, y, l + w, y + h)
        fill.color = Color.argb(150, 120, 140, 145)
        c.drawRoundRect(rect, h * 0.3f, h * 0.3f, fill)
        labels.color = Color.BLACK
        c.drawText(s, l + h * 0.4f, y + h * 0.72f, labels)
        labels.isFakeBoldText = false
    }

    private fun panel(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        rect.set(l, t, r, b)
        fill.color = panel
        c.drawRoundRect(rect, W * 0.015f, W * 0.015f, fill)
        stroke.color = Color.argb(90, 120, 140, 145)
        stroke.strokeWidth = 2f
        c.drawRoundRect(rect, W * 0.015f, W * 0.015f, stroke)
    }

    private fun drawCompactGear(c: Canvas, l: Float, top: Float, r: Float, b: Float) {
        rect.set(l, top, r, b)
        fill.color = gearBlock
        c.drawRoundRect(rect, W * 0.02f, W * 0.02f, fill)
        stroke.color = Color.rgb(90, 104, 108)
        stroke.strokeWidth = 3f
        c.drawRoundRect(rect, W * 0.02f, W * 0.02f, stroke)
        val cx = (l + r) / 2f
        val cy = (top + b) / 2f
        val h = b - top
        val g = when { !dash.canOk || t.gear == Telem.GEAR_UNKNOWN -> "-"; t.gear == 0 -> "N"; else -> t.gear.toString() }
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = h * 0.92f
        digits.color = canCol(if (g == "N") green else yellow)
        c.drawText(g, cx, cy + digits.textSize * 0.36f, digits)
        val ax = r - (r - l) * 0.14f
        if (dash.canOk && dash.logic.shiftUp && shiftFlashOn()) drawArrow(c, ax, top + h * 0.30f, h * 0.08f, true, red)
        if (dash.canOk && dash.logic.shiftDown && shiftFlashOn()) drawArrow(c, ax, b - h * 0.20f, h * 0.08f, false, blue)
    }

    /** Split strip: big digits for one half-height panel, held to the width of [widest]. */
    private fun compactRowText(rowH: Float, w: Float, widest: String) {
        digits.textSize = rowH * 0.84f
        val room = w * 0.92f
        val tw = digits.measureText(widest)
        if (tw > room) digits.textSize *= room / tw
    }

    /** Coolant or battery, taking turns: the value alone in the status colour, both at one size. */
    private fun drawCompactValue(c: Canvas, l: Float, top: Float, r: Float, b: Float, coolant: Boolean) {
        panel(c, l, top, r, b)
        val h = b - top
        val cy = (top + b) / 2f
        val col: Int
        val value: String
        if (coolant) {
            col = canCol(levelColour(dash.logic.coolant))
            value = (if (dash.canOk) t.coolantC else null)?.let { "${f0(it)}°" } ?: "--°"
        } else {
            col = levelColour(dash.logic.battery)
            value = if (dash.vbatShown > 0) "${f1(dash.vbatShown)}V" else "--.-V"
        }
        // sized to the widest voltage, so the coolant reading is the same height
        compactRowText(h, r - l, "88.8V")
        digits.color = col
        digits.textAlign = Paint.Align.CENTER
        c.drawText(value, (l + r) / 2f, cy + digits.textSize * 0.36f, digits)
    }

    // ================================================================== Fuel
    private fun drawFuel(c: Canvas) {
        val f = dash.fuel
        drawHeader(c, "FUEL")
        // range
        val rc = rangeColour()
        drawPump(c, W * 0.07f, H * 0.130f, H * 0.045f, rc)
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.020f
        labels.color = label
        c.drawText("RANGE", W * 0.07f + H * 0.06f, H * 0.120f, labels)
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.13f
        digits.color = rc
        c.drawText(f0(f.rangeKm), W * 0.78f, H * 0.250f, digits)
        labels.textSize = H * 0.030f
        labels.color = text
        c.drawText("km", W * 0.80f, H * 0.250f, labels)

        // tank gauge
        val left = W * 0.06f
        val right = W * 0.94f
        val y = H * 0.315f
        fuelBar(c, left, right, y + H * 0.012f, H * 0.010f)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.020f
        labels.color = label
        c.drawText("E", left, y + H * 0.065f, labels)
        c.drawText("F", right, y + H * 0.065f, labels)
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = H * 0.034f
        digits.color = text
        c.drawText("${f1(f.litres)} L of ${f1(f.capacity)} L", W / 2f, y + H * 0.068f, digits)

        // tiles
        val tw = W * 0.425f
        val th = H * 0.115f
        val x1 = W * 0.06f
        val x2 = W * 0.515f
        var ty = H * 0.425f
        drawTile(c, x1, ty, tw, th, "AVG SINCE FILL", if (f.avgL100 > 0) f1(f.avgL100) else "--", "L/100")
        // always L/100 (no switching to L/h when stopped); "--" below walking pace
        drawTile(c, x2, ty, tw, th, "NOW", if (f.instL100 > 0) f1(f.instL100) else "--", "L/100")
        ty += th + H * 0.02f
        drawTile(c, x1, ty, tw, th, "USED SINCE FILL", f1(f.usedSinceFill), "L")
        drawTile(c, x2, ty, tw, th, "SINCE FILL", f0(f.kmSinceFill), "km")

        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.019f
        labels.color = label
        c.drawText("Learned factor x${String.format(Locale.US, "%.2f", f.kRatio)} from ${f.learnedFills} full fill-ups", W * 0.06f, H * 0.72f, labels)
        c.drawText("No fuel sensor: estimated from rpm and throttle.", W * 0.06f, H * 0.75f, labels)
        button(c, W * 0.18f, H * 0.80f, W * 0.82f, H * 0.865f, "FILL UP", primary = true) { dash.openFillUp() }
    }

    private fun drawFuelEditor(c: Canvas) {
        val f = dash.fuel
        val r = drawSheet(c, "FILL-UP", emptyList(), tall = true)
        val l = r.left + r.width() * 0.05f
        val rr = r.right - r.width() * 0.05f
        val gap = r.width() * 0.04f
        val half = (rr - l - gap) / 2f
        // type
        var y = r.top + H * 0.075f
        val bh = H * 0.058f
        button(c, l, y, l + half, y + bh, "FULL TANK", selected = f.editFull) { f.editSetFull(true) }
        button(c, rr - half, y, rr, y + bh, "AMOUNT", selected = !f.editFull) { f.editSetFull(false) }
        // litres (the number's box sits clear of the buttons above)
        y += bh + H * 0.105f
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = H * 0.075f
        digits.color = yellow
        val litresText = "${String.format(Locale.US, "%.2f", f.editLitres)} L"
        c.drawText(litresText, r.centerX(), y, digits)
        // tap the number to type it exactly (calibration)
        val tw = digits.measureText(litresText)
        val box = RectF(r.centerX() - tw / 2f - W * 0.04f, y - digits.textSize, r.centerX() + tw / 2f + W * 0.04f, y + H * 0.012f)
        stroke.color = Color.argb(120, 150, 170, 172)
        stroke.strokeWidth = 2f
        c.drawRoundRect(box, H * 0.01f, H * 0.01f, stroke)
        buttons.add(Btn(box) { dash.typeFillLitres() })
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.019f
        labels.color = label
        c.drawText(if (f.editFull) "pumped to fill the tank (0 = don't learn)" else if (f.editLitres < 0f) "taken out of the tank" else "added to the tank (minus = taken out)", r.centerX(), y + H * 0.032f, labels)
        c.drawText("tap the number to type it", r.centerX(), y + H * 0.056f, labels)
        // steppers (clear of CANCEL / SAVE below)
        y += H * 0.070f
        val q = (rr - l - gap * 3) / 4f
        val steps = listOf("−1" to -1f, "−0.1" to -0.1f, "+0.1" to 0.1f, "+1" to 1f)
        for ((i, st) in steps.withIndex()) {
            val x = l + i * (q + gap)
            button(c, x, y, x + q, y + bh, st.first) { f.editStepLitres(st.second) }
        }
        // save / cancel
        val by = r.bottom - H * 0.025f - bh
        button(c, l, by, l + half, by + bh, "CANCEL") { f.editCancel() }
        button(c, rr - half, by, rr, by + bh, "SAVE", primary = true) { dash.saveFillUp() }
    }

    // ================================================================== Trip
    private fun drawTrip(c: Canvas) {
        drawHeader(c, "TRIP")
        drawTripSet(c, "TODAY", dash.trip.today, H * 0.095f)
        drawTripSet(c, "SINCE REFUEL", dash.trip.sinceRefuel, H * 0.505f)
    }

    private fun drawTripSet(c: Canvas, title: String, s: TripSet, top: Float) {
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.024f
        labels.isFakeBoldText = true
        labels.color = orange
        c.drawText(title, W * 0.06f, top + H * 0.030f, labels)
        labels.isFakeBoldText = false
        digits.textAlign = Paint.Align.RIGHT
        digits.textSize = H * 0.10f
        digits.color = text
        c.drawText(f1(s.km), W * 0.80f, top + H * 0.125f, digits)
        labels.textSize = H * 0.028f
        labels.color = text
        c.drawText("km", W * 0.82f, top + H * 0.125f, labels)
        val gap = W * 0.025f
        val tw = (W * 0.88f - gap * 2) / 3
        val th = H * 0.10f
        var y = top + H * 0.150f
        drawTile(c, W * 0.06f, y, tw, th, "FUEL", f1(s.fuelL), "L")
        drawTile(c, W * 0.06f + tw + gap, y, tw, th, "AVERAGE", if (s.avgL100 > 0) f1(s.avgL100) else "--", "L/100")
        drawTile(c, W * 0.06f + 2 * (tw + gap), y, tw, th, "RIDING", hm(s.movingS))
        y += th + H * 0.015f
        drawTile(c, W * 0.06f, y, tw, th, "AVG SPEED", if (s.avgKmh > 0) f0(s.avgKmh) else "--", "km/h")
        drawTile(c, W * 0.06f + tw + gap, y, tw, th, "MAX SPEED", f0(s.maxKmh), "km/h")
    }

    // ================================================================== Tyres
    private fun drawTyres(c: Canvas) {
        drawHeader(c, "TYRES")
        drawTyreTile(c, "FRONT", dash.tpms.front, DashConfig.TPMS_FRONT_LOW_BAR, H * 0.11f)
        drawTyreTile(c, "REAR", dash.tpms.rear, DashConfig.TPMS_REAR_LOW_BAR, H * 0.47f)
        button(c, W * 0.18f, H * 0.885f, W * 0.82f, H * 0.945f, "PAIR SENSORS") { dash.tpms.pairOpen() }
    }

    private fun drawTyreTile(c: Canvas, name: String, r: TyreReading, lowBar: Float, top: Float) {
        val h = H * 0.33f
        val low = r.valid && !r.stale && r.bar < lowBar
        rect.set(W * 0.06f, top, W * 0.94f, top + h)
        fill.color = if (low && flashOn()) Color.argb(200, 150, 20, 20) else panel
        c.drawRoundRect(rect, h * 0.06f, h * 0.06f, fill)
        stroke.color = if (low) red else Color.argb(90, 120, 140, 145)
        stroke.strokeWidth = if (low) 6f else 2f
        c.drawRoundRect(rect, h * 0.06f, h * 0.06f, stroke)
        labels.textAlign = Paint.Align.LEFT
        labels.textSize = H * 0.026f
        labels.isFakeBoldText = true
        labels.color = orange
        c.drawText(name, rect.left + W * 0.05f, top + H * 0.045f, labels)
        labels.isFakeBoldText = false
        labels.textAlign = Paint.Align.RIGHT
        labels.textSize = H * 0.018f
        labels.color = label
        if (r.paired) c.drawText("sensor ${r.tag}", rect.right - W * 0.05f, top + H * 0.045f, labels)

        when {
            !r.paired -> centreNote(c, "NOT PAIRED", "2 taps to pair", top + h * 0.55f)
            !r.valid -> centreNote(c, "WAITING", "no reading yet - spin the wheel", top + h * 0.55f)
            else -> {
                val col = when { r.stale -> faint; low -> if (flashOn()) yellow else text; else -> text }
                val value = if (DashConfig.TPMS_PSI) f0(r.bar * 14.5038f) else String.format(Locale.US, "%.2f", r.bar)
                digits.textAlign = Paint.Align.RIGHT
                digits.textSize = h * 0.48f
                digits.color = col
                c.drawText(value, W * 0.70f, top + h * 0.66f, digits)
                labels.textAlign = Paint.Align.LEFT
                labels.textSize = H * 0.030f
                labels.color = col
                c.drawText(if (DashConfig.TPMS_PSI) "psi" else "bar", W * 0.72f, top + h * 0.66f, labels)
                labels.textSize = H * 0.020f
                labels.color = if (r.stale) faint else label
                val age = if (r.ageS < 60) "${r.ageS} s ago" else "${r.ageS / 60} min ago"
                val batt = if (r.battV > 0) "  ·  cell ${f1(r.battV)} V" + (if (r.battV < DashConfig.TPMS_SENSOR_BATT_LOW_V) " LOW" else "") else ""
                c.drawText("${r.tempC}°C  ·  $age$batt", rect.left + W * 0.05f, top + h * 0.90f, labels)
            }
        }
    }

    private fun centreNote(c: Canvas, big: String, small: String, y: Float) {
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = H * 0.045f
        digits.color = label
        c.drawText(big, W / 2f, y, digits)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.020f
        labels.color = faint
        c.drawText(small, W / 2f, y + H * 0.040f, labels)
    }

    private fun drawPairing(c: Canvas) {
        val p = dash.tpms
        val r = drawSheet(c, if (p.pairStep == 0) "PAIR FRONT SENSOR" else "PAIR REAR SENSOR",
            listOf("Tap a sensor, then assign it"), tall = true)
        val seen = p.seen()
        val l = r.left + r.width() * 0.05f
        val rr = r.right - r.width() * 0.05f
        val gap = r.width() * 0.04f
        val third = (rr - l - gap * 2) / 3f
        val bh = H * 0.058f
        val by = r.bottom - H * 0.075f - bh
        button(c, l, by, l + third, by + bh, "CANCEL") { p.pairCancel() }
        button(c, l + third + gap, by, l + 2 * third + gap, by + bh, "SKIP") { p.pairSkip() }
        button(c, rr - third, by, rr, by + bh, if (p.pairStep == 0) "SET FRONT" else "SET REAR", primary = true,
            enabled = p.pairSel < seen.size) { p.pairAssign() }
        if (seen.isEmpty()) {
            labels.textAlign = Paint.Align.CENTER
            labels.textSize = H * 0.022f
            labels.color = label
            c.drawText("Listening for sensors… spin the wheel", r.centerX(), r.top + r.height() * 0.35f, labels)
            return
        }
        val rowH = r.height() * 0.11f
        var y = r.top + r.height() * 0.13f
        for ((i, s) in seen.withIndex()) {
            val sel = i == p.pairSel
            rect.set(r.left + W * 0.03f, y, r.right - W * 0.03f, y + rowH * 0.85f)
            fill.color = if (sel) sage else Color.argb(80, 255, 255, 255)
            c.drawRoundRect(rect, rowH * 0.15f, rowH * 0.15f, fill)
            mono.textSize = rowH * 0.36f
            mono.color = if (sel) Color.BLACK else text
            mono.textAlign = Paint.Align.LEFT
            c.drawText("${s.tag}  ${s.type.padEnd(6)} ${f0(s.bar * 14.5038f)} psi  ${s.rssi} dBm", rect.left + W * 0.03f, rect.centerY() + mono.textSize * 0.35f, mono)
            val idx = i
            buttons.add(Btn(RectF(rect)) { p.pairSelect(idx) })
            y += rowH
        }
    }

    // ================================================================== Diagnostics
    private fun drawDiag(c: Canvas) {
        drawHeader(c, "DIAGNOSTICS")
        val s = dash.parser.stats
        val ble = dash.ble
        val g = dash.gps
        val b = dash.battery
        fun on(f: Int) = if (t.has(f)) "ON" else "off"
        val lines = listOf(
            "Swipe left or right to change page" to label,
            "bike    ${dash.bike.label}  (tap to change)" to orange,
            "source  ${dash.source.label}" + (if (dash.source == Dash.Source.SIM) "  ${dash.simulator.phaseName}" else "") to text,
            "link    ${if (alive) "OK" else "NO LINK"}  ${"%.1f".format(Locale.US, s.framesPerSec)} fps" to (if (alive) green else red),
            "        ok=${s.framesOk} crc=${s.crcErrors} drops=${s.seqDrops}" to text,
            "ble     ${ble?.state ?: "-"} ${ble?.deviceName ?: ""}" to text,
            "limit   ${if (dash.showSpeedLimit) dash.speedLimit?.status ?: "-" else "off"}" to text,
            "ridelog ${dash.rideLog?.let { if (it.recording) "REC ${it.fileName}" else "idle ${it.fileName}" } ?: "-"}" to
                (if (dash.rideLog?.recording == true) green else text),
            "        mtu=${ble?.mtu} rssi=${ble?.rssi} reconn=${ble?.reconnects}" to text,
            "node    sending ${when (ble?.nodeSim) { true -> "SIM data"; false -> "LIVE bike data"; null -> "-" }}" to
                (if (ble?.nodeSim != null && ble.nodeSim != (dash.source == Dash.Source.SIM)) amber else text),
            "update  ${dash.nodeUpdateStatus ?: "-"}" to when {
                dash.nodeUpdateStatus?.startsWith("ready") == true -> green
                dash.nodeUpdateStatus?.let { it.startsWith("failed") || it.startsWith("refused") } == true -> red
                dash.nodeUpdating -> amber
                else -> text
            },
            "canlogs ${dash.logsStatus ?: "-"}" to when {
                dash.logsStatus?.startsWith("done") == true -> green
                dash.logsStatus?.startsWith("failed") == true -> red
                dash.logsActive -> amber
                else -> text
            },
            "mode    ${dash.appliance}" to text,
            "saving  ${if (dash.source == Dash.Source.LIVE) "on" else "off (SIM)"}" to text,
            "" to text,
            "rpm ${t.rpm}  gear ${if (t.gear == Telem.GEAR_UNKNOWN) "?" else t.gear}  thr ${t.throttle}" to text,
            "coolant ${t.coolantC ?: "?"}${if (dash.logic.fanOn) " fan" else ""}  vbat ${t.vbatV ?: "?"}" to text,
            "wheel F ${t.wheelFront}  R ${t.wheelRear}" to text,
            "CAN ${if (t.has(Telem.FLAG_CAN_OK)) "OK" else "NO DATA"}  clutch ${on(Telem.FLAG_CLUTCH_IN)}  map2 ${on(Telem.FLAG_MAP2)}" to text,
            "kill-run ${on(Telem.FLAG_KILL_RUN)}  stand-up ${on(Telem.FLAG_STAND_UP)}" to text,
            "" to text,
            "gps     ${g.source} fix=${g.fix} sats=${g.sats} ±${f0(g.accuracyM)} m" to text,
            "phone   ${if (dash.phoneGps?.enabled == true) "location on" else "location OFF"}  seen=${dash.phoneGps?.satellitesSeen ?: 0}" to text,
            "node    fix=${t.fix} sats=${t.sats} hdop=${t.hdopX10 / 10f}" to text,
            "" to text,
            "battery ${b.health}  rest ${f1(b.lastRest)} V" to text,
            "        cranks ${b.history.joinToString(" ") { f1(it) }}" to text,
            "tyres   ${dash.tpms.seen().size} sensors heard" to text,
        )
        mono.textAlign = Paint.Align.LEFT
        mono.textSize = W * 0.034f
        var y = H * 0.11f
        for ((line, col) in lines) {
            mono.color = col
            c.drawText(line, W * 0.05f, y, mono)
            // blank lines are a small gap, so the text ends above the button rows
            y += mono.textSize * (if (line.isEmpty()) 0.28f else 1.32f)
        }
        // the "bike" line (second) is the BIKE setting: tap it to change bike (only the Husqvarna 701 so far)
        val bikeY = H * 0.11f + mono.textSize * 1.32f
        buttons.add(Btn(RectF(W * 0.03f, bikeY - mono.textSize * 1.1f, W * 0.97f, bikeY + mono.textSize * 0.4f)) { dash.nextBike() })
        val by = H * 0.875f
        val bh = H * 0.055f
        val gap = W * 0.025f
        val bw = (W * 0.90f - gap * 2) / 3f
        val x0 = W * 0.05f
        // LIVE | SIM switch: the lit half is the data being shown; tap the other half to change
        val sim = dash.source == Dash.Source.SIM
        val half = (bw - W * 0.01f) / 2f
        button(c, x0, by, x0 + half, by + bh, "LIVE", selected = !sim) { dash.setSource(Dash.Source.LIVE) }
        button(c, x0 + bw - half, by, x0 + bw, by + bh, "SIM", primary = sim) { dash.setSource(Dash.Source.SIM) }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("DATA SOURCE", x0 + bw / 2f, by - H * 0.010f, labels)
        // main page throttle bar on or off
        val ty = by - bh - H * 0.040f
        button(c, x0, ty, x0 + bw, ty + bh, if (dash.showThrottle) "THROTTLE ON" else "THROTTLE OFF",
            selected = dash.showThrottle) { dash.toggleThrottle() }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("MAIN PAGE", x0 + bw / 2f, ty - H * 0.010f, labels)
        // close the dash and give the phone back as normal Android (tap twice, stopped)
        val ex = x0 + bw + gap
        button(c, ex, ty, ex + bw, ty + bh, if (dash.exitArmed) "TAP AGAIN" else "EXIT DASH",
            primary = dash.exitArmed) { dash.exitPress() }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("TO ANDROID", ex + bw / 2f, ty - H * 0.010f, labels)
        // CAN node over-the-air update: tap = start / stop, hold = Wi-Fi details
        val ux = x0 + 2 * (bw + gap)
        button(c, ux, ty, ux + bw, ty + bh, if (dash.nodeUpdating) "STOP UPDATE" else "NODE UPDATE",
            primary = dash.nodeUpdating, hold = { dash.editWifi() }) { dash.nodeUpdatePress() }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("HOLD: WI-FI", ux + bw / 2f, ty - H * 0.010f, labels)
        // copy the CAN node's SD logs to the phone over Wi-Fi (same Wi-Fi as NODE UPDATE)
        val ly = ty - bh - H * 0.040f
        button(c, ux, ly, ux + bw, ly + bh, if (dash.logsActive) "GETTING LOGS" else "CAN LOGS",
            primary = dash.logsActive) { dash.logsPress() }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("SD CARD TO PHONE", ux + bw / 2f, ly - H * 0.010f, labels)
        // speed limit sign beside the speed (main page and strip) on or off
        button(c, x0, ly, x0 + bw, ly + bh, if (dash.showSpeedLimit) "LIMIT ON" else "LIMIT OFF",
            selected = dash.showSpeedLimit) { dash.toggleSpeedLimit() }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("SPEED SIGN", x0 + bw / 2f, ly - H * 0.010f, labels)
        // handlebar Bluetooth remote: tap toggles on/off, hold starts the learn-buttons setup
        val rx = x0 + bw + gap
        button(c, rx, ly, rx + bw, ly + bh, if (DashRemote.enabled(context)) "REMOTE ON" else "REMOTE OFF",
            selected = DashRemote.enabled(context),
            hold = { DashRemote.learnStep = 0; invalidate() }) { DashRemote.setEnabled(context, !DashRemote.enabled(context)) }
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.016f
        labels.color = label
        c.drawText("HOLD: SET UP", rx + bw / 2f, ly - H * 0.010f, labels)
        button(c, x0 + bw + gap, by, x0 + 2 * bw + gap, by + bh, "BRIGHT ${dash.brightnessText}") { dash.stepBrightness() }
        button(c, x0 + 2 * (bw + gap), by, x0 + 3 * bw + 2 * gap, by + bh, if (dash.maintenanceArmed) "TAP AGAIN" else "SETTINGS",
            primary = dash.maintenanceArmed) { dash.maintenancePress() }
    }

    // ================================================================== MotoScan
    /** Fault codes from the bike (MotoScan.kt). Dash leaves this page by itself if the engine starts. */
    private fun drawScan(c: Canvas) {
        drawHeader(c, "MOTOSCAN")
        val m = dash.motoScan
        val sessionCol = when (m.session) {
            MotoScan.Session.CLEAR_ALLOWED -> amber
            MotoScan.Session.READ_ONLY -> green
            MotoScan.Session.OFF -> label
            else -> text
        }
        val lines = ArrayList<Pair<String, Int>>()
        lines += "Engine off, ignition on. Node LED is blue during a session." to label
        lines += "session ${when (m.session) {
            MotoScan.Session.OFF -> "off (node listen-only)"
            MotoScan.Session.STARTING -> "starting"
            MotoScan.Session.READ_ONLY -> "READ ONLY"
            MotoScan.Session.CLEAR_ALLOWED -> "CLEARING ALLOWED"
            MotoScan.Session.STOPPING -> "stopping"
        }}" to sessionCol
        lines += "sender  ${(m.bus ?: "?").uppercase()} bus${if (m.nodeClearAllowed) "" else ", read-only build"}" to label
        lines += "ecu     ${m.ecu?.let { "${it.label}  (${m.ecuIndex + 1}/${m.ecus.size})" } ?: "-"}" to text
        lines += m.status to (if (m.busy) amber else orange)
        lines += "" to text
        val codes = m.dtcs
        when {
            codes == null -> {}
            codes.isEmpty() -> lines += "No fault codes stored" to green
            else -> for (d in codes.take(9)) {
                lines += "${d.code.padEnd(9)} ${d.status}${if (d.mil) "  MIL" else ""}" to
                    (if (d.status == "pending" || d.status == "history") amber else red)
                lines += "          ${d.text}" to label
            }
        }
        if (codes != null && codes.size > 9) lines += "+ ${codes.size - 9} more" to label
        if (m.info.isNotEmpty()) {
            lines += "" to text
            for ((k, v) in m.info) lines += "${k.take(12).padEnd(12)} $v" to text
        }

        mono.textAlign = Paint.Align.LEFT
        mono.textSize = W * 0.034f
        var y = H * 0.11f
        for ((line, col) in lines) {
            mono.color = col
            c.drawText(line, W * 0.05f, y, mono)
            y += mono.textSize * (if (line.isEmpty()) 0.28f else 1.32f)
        }

        val by = H * 0.875f
        val bh = H * 0.055f
        val gap = W * 0.025f
        val bw = (W * 0.90f - gap * 2) / 3f
        val x0 = W * 0.05f
        val x1 = x0 + bw + gap
        val x2 = x0 + 2 * (bw + gap)
        val ty = by - bh - H * 0.040f
        val idle = !m.busy
        fun caption(x: Float, yy: Float, s: String) {
            labels.textAlign = Paint.Align.CENTER
            labels.textSize = H * 0.016f
            labels.color = label
            c.drawText(s, x + bw / 2f, yy - H * 0.010f, labels)
        }
        // top row: next ECU | ECU info | stop
        button(c, x0, ty, x0 + bw, ty + bh, "NEXT ECU", enabled = idle && m.ecus.size > 1) { m.nextEcu() }
        button(c, x1, ty, x1 + bw, ty + bh, "ECU INFO", enabled = idle && m.on && m.ecu != null) { m.infoPress() }
        button(c, x2, ty, x2 + bw, ty + bh, "STOP", enabled = m.session != MotoScan.Session.OFF) { m.stop() }
        caption(x2, ty, "NODE BACK TO LISTEN")
        // bottom row: scan (hold: clearing session) | read | clear (twice)
        button(c, x0, by, x0 + bw, by + bh, "SCAN", selected = m.on, enabled = idle,
            hold = { m.clearSessionPress() }) { m.scanPress() }
        caption(x0, by, if (m.nodeClearAllowed) "HOLD: ALLOW CLEAR" else "READ-ONLY NODE")
        button(c, x1, by, x1 + bw, by + bh, "READ CODES", enabled = idle && m.ecu != null) { m.readPress() }
        button(c, x2, by, x2 + bw, by + bh, if (m.clearArmed) "TAP AGAIN" else "CLEAR CODES",
            primary = m.clearArmed,
            enabled = idle && m.session == MotoScan.Session.CLEAR_ALLOWED && m.ecu != null) { m.clearPress() }
        caption(x2, by, if (m.session == MotoScan.Session.CLEAR_ALLOWED) "TAP TWICE" else "READ-ONLY SESSION")
    }

    // ================================================================== overlays
    private fun drawHint(c: Canvas, s: String) {
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.018f
        labels.color = faint
        c.drawText(s, W / 2f, H * 0.955f, labels)
    }

    /** A dark sheet in the middle of the screen, title on top, help lines at the bottom. */
    private fun drawSheet(c: Canvas, title: String, help: List<String>, tall: Boolean = false): RectF {
        buttons.clear()                    // modal: nothing underneath takes touches
        fill.color = Color.argb(150, 0, 0, 0)
        c.drawRect(0f, 0f, W, H, fill)
        val r = RectF(W * 0.05f, H * (if (tall) 0.14f else 0.26f), W * 0.95f, H * (if (tall) 0.86f else 0.66f))
        fill.color = Color.rgb(28, 38, 43)
        c.drawRoundRect(r, W * 0.03f, W * 0.03f, fill)
        stroke.color = orange
        stroke.strokeWidth = 4f
        c.drawRoundRect(r, W * 0.03f, W * 0.03f, stroke)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = H * 0.026f
        labels.isFakeBoldText = true
        labels.color = orange
        c.drawText(title, r.centerX(), r.top + H * 0.045f, labels)
        labels.isFakeBoldText = false
        labels.textSize = H * 0.019f
        labels.color = label
        var y = r.bottom - H * 0.025f - (help.size - 1) * H * 0.028f
        for (l in help) { c.drawText(l, r.centerX(), y, labels); y += H * 0.028f }
        return r
    }

    private fun drawOption(c: Canvas, x: Float, y: Float, w: Float, h: Float, s: String, sel: Boolean) {
        rect.set(x, y, x + w, y + h)
        if (sel) { fill.color = sage; c.drawRoundRect(rect, h * 0.15f, h * 0.15f, fill) }
        else { stroke.color = faint; stroke.strokeWidth = 3f; c.drawRoundRect(rect, h * 0.15f, h * 0.15f, stroke) }
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = h * 0.36f
        digits.color = if (sel) Color.BLACK else label
        c.drawText(s, rect.centerX(), rect.centerY() + digits.textSize * 0.36f, digits)
    }

    private fun drawAlert(c: Canvas, a: Dash.Alert) {
        val top = if (compact) H * 0.03f else H * 0.085f
        val h = if (compact) H * 0.44f else H * 0.11f
        rect.set(W * 0.03f, top, W * 0.97f, top + h)
        fill.color = if (a.bad) (if (flashOn()) red else Color.rgb(140, 20, 20)) else amber
        c.drawRoundRect(rect, h * 0.12f, h * 0.12f, fill)
        val fg = if (a.bad) yellow else Color.BLACK
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = h * 0.38f
        digits.color = fg
        c.drawText(a.line1, W / 2f, top + h * 0.45f, digits)
        labels.textAlign = Paint.Align.CENTER
        labels.textSize = h * 0.20f
        labels.color = if (a.bad) Color.WHITE else Color.BLACK
        c.drawText(a.line2, W / 2f, top + h * 0.80f, labels)
        buttons.add(Btn(RectF(rect)) { dash.dismissAlert() })      // tap to dismiss for 5 minutes
    }

    private var gestureInsetPx = -1

    @Suppress("DEPRECATION")
    private fun bottomGestureInset(): Float {
        if (gestureInsetPx < 0) {
            val ins = rootWindowInsets ?: return 0f
            gestureInsetPx = if (android.os.Build.VERSION.SDK_INT >= 30)
                ins.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom
            else ins.stableInsetBottom
        }
        // Gesture nav reports a small inset (about 16 to 24 dp); 3-button nav a larger one.
        // Cap it so the dots never climb into the page content.
        return minOf(gestureInsetPx.toFloat(), 32f * resources.displayMetrics.density)
    }

    private fun drawPageDots(c: Canvas) {
        val pages = dash.visiblePages
        val n = pages.size
        val r = W * 0.008f
        // Keep the dots clear of the gesture bar (S23 FE): the bars are hidden, but the
        // gesture handle area still sits at the very bottom of the screen.
        val y = H - maxOf(r * 4f, bottomGestureInset() + r * 2f)
        for (i in 0 until n) {
            fill.color = if (pages[i] == dash.page) label else faint
            c.drawCircle(W / 2f + (i - (n - 1) / 2f) * r * 4f, y, r, fill)
        }
    }

    /** Red-outlined banner: NO LINK (no frames from the node) or NO CAN DATA (node up, bike bus silent). */
    private fun drawNoLink(c: Canvas, msg: String, cy: Float, h: Float) {
        labels.textAlign = Paint.Align.CENTER
        digits.textAlign = Paint.Align.CENTER
        digits.textSize = h * 0.60f
        val w = min(W * 0.92f, max(W * 0.70f, digits.measureText(msg) + W * 0.12f))
        rect.set((W - w) / 2f, cy - h / 2f, (W + w) / 2f, cy + h / 2f)
        fill.color = Color.argb(235, 10, 14, 16)
        c.drawRoundRect(rect, h * 0.2f, h * 0.2f, fill)
        stroke.color = red
        stroke.strokeWidth = 6f
        c.drawRoundRect(rect, h * 0.2f, h * 0.2f, stroke)
        digits.color = red
        c.drawText(msg, W / 2f, cy + digits.textSize * 0.36f, digits)
    }

    private fun drawToast(c: Canvas, s: String) {
        labels.textAlign = Paint.Align.CENTER
        val u = if (compact) H * 0.30f else H * 0.10f
        labels.textSize = u * 0.24f
        labels.isFakeBoldText = true
        val tw = min(W * 0.9f, labels.measureText(s) + W * 0.10f)
        val th = u * 0.5f
        val cy = if (compact) H * 0.42f else H * 0.70f
        rect.set((W - tw) / 2f, cy - th / 2f, (W + tw) / 2f, cy + th / 2f)
        fill.color = Color.rgb(48, 60, 64)
        c.drawRoundRect(rect, th * 0.3f, th * 0.3f, fill)
        labels.color = text
        c.drawText(s, W / 2f, cy + labels.textSize * 0.36f, labels)
        labels.isFakeBoldText = false
    }

    // ================================================================== icons
    /** Radiator fan: three swept blades round a hub, turning about once a second. */
    /** Australian-style speed limit sign: white disc, red ring, black number. */
    private val signPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private fun drawLimitSign(c: Canvas, cx: Float, cy: Float, d: Float, kmh: Int) {
        val r = d / 2f
        signPaint.style = Paint.Style.FILL
        signPaint.color = Color.WHITE
        c.drawCircle(cx, cy, r, signPaint)
        signPaint.style = Paint.Style.STROKE
        signPaint.color = red
        signPaint.strokeWidth = d * 0.11f
        c.drawCircle(cx, cy, r - signPaint.strokeWidth / 2f, signPaint)
        signPaint.style = Paint.Style.FILL
        signPaint.color = Color.BLACK
        val s = kmh.toString()
        signPaint.textSize = d * (if (s.length >= 3) 0.36f else 0.46f)
        c.drawText(s, cx, cy + signPaint.textSize * 0.36f, signPaint)
    }

    private fun drawFan(c: Canvas, cx: Float, cy: Float, r: Float, col: Int) {
        val base = (SystemClock.elapsedRealtime() % 1000L) / 1000f * 360f
        fill.color = col
        for (b in 0..2) {
            val a0 = Math.toRadians((base + b * 120f).toDouble())
            val a1 = Math.toRadians((base + b * 120f + 52f).toDouble())
            val p = android.graphics.Path()
            p.moveTo(cx, cy)
            p.lineTo(cx + r * Math.cos(a0).toFloat(), cy + r * Math.sin(a0).toFloat())
            p.quadTo(cx + r * 1.1f * Math.cos((a0 + a1) / 2).toFloat(), cy + r * 1.1f * Math.sin((a0 + a1) / 2).toFloat(),
                cx + r * Math.cos(a1).toFloat(), cy + r * Math.sin(a1).toFloat())
            p.close()
            c.drawPath(p, fill)
        }
        fill.color = Color.BLACK
        c.drawCircle(cx, cy, r * 0.22f, fill)
        stroke.color = col
        stroke.strokeWidth = r * 0.12f
        c.drawCircle(cx, cy, r * 0.22f, stroke)
    }

    private fun drawThermometer(c: Canvas, x: Float, cy: Float, s: Float, col: Int) {
        fill.color = col
        stroke.color = col
        stroke.strokeWidth = s * 0.09f
        rect.set(x + s * 0.38f, cy - s * 0.5f, x + s * 0.62f, cy + s * 0.15f)
        c.drawRoundRect(rect, s * 0.12f, s * 0.12f, fill)
        c.drawCircle(x + s * 0.5f, cy + s * 0.28f, s * 0.22f, fill)
        for (i in 0..2) {
            val ly = cy - s * 0.4f + i * s * 0.17f
            c.drawLine(x + s * 0.68f, ly, x + s * 0.90f, ly, stroke)
        }
    }

    private fun drawBatteryIcon(c: Canvas, x: Float, y: Float, s: Float, col: Int) {
        stroke.color = col
        stroke.strokeWidth = s * 0.10f
        fill.color = col
        rect.set(x, y - s * 0.55f, x + s * 1.3f, y + s * 0.35f)
        c.drawRoundRect(rect, s * 0.08f, s * 0.08f, stroke)
        c.drawRect(x + s * 0.18f, y - s * 0.72f, x + s * 0.40f, y - s * 0.55f, fill)
        c.drawRect(x + s * 0.90f, y - s * 0.72f, x + s * 1.12f, y - s * 0.55f, fill)
        c.drawLine(x + s * 0.22f, y - s * 0.10f, x + s * 0.48f, y - s * 0.10f, stroke)
        c.drawLine(x + s * 0.82f, y - s * 0.10f, x + s * 1.08f, y - s * 0.10f, stroke)
        c.drawLine(x + s * 0.95f, y - s * 0.23f, x + s * 0.95f, y + s * 0.03f, stroke)
    }

    /** Fuel pump: body, window and nozzle hose. */
    private fun drawPump(c: Canvas, x: Float, cy: Float, s: Float, col: Int) {
        fill.color = col
        stroke.color = col
        stroke.strokeWidth = s * 0.10f
        rect.set(x, cy - s * 0.5f, x + s * 0.6f, cy + s * 0.5f)
        c.drawRoundRect(rect, s * 0.08f, s * 0.08f, fill)
        fill.color = bgTop
        c.drawRect(x + s * 0.12f, cy - s * 0.38f, x + s * 0.48f, cy - s * 0.12f, fill)
        c.drawLine(x + s * 0.6f, cy - s * 0.25f, x + s * 0.82f, cy - s * 0.1f, stroke)
        c.drawLine(x + s * 0.82f, cy - s * 0.1f, x + s * 0.82f, cy + s * 0.32f, stroke)
    }

    private fun drawArrow(c: Canvas, cx: Float, cy: Float, s: Float, up: Boolean, col: Int) {
        path.reset()
        if (up) { path.moveTo(cx, cy - s); path.lineTo(cx + s, cy + s * 0.7f); path.lineTo(cx - s, cy + s * 0.7f) }
        else { path.moveTo(cx, cy + s); path.lineTo(cx + s, cy - s * 0.7f); path.lineTo(cx - s, cy - s * 0.7f) }
        path.close()
        fill.color = col
        c.drawPath(path, fill)
    }
}

/** Header clock and phone battery %: 20% smaller than the old 0.060 H (Damien, 2026-12-13). */
private const val HEADER_DIGITS = 0.048f
/** Baseline below the header base, keeping the smaller digits centred where the old ones were. */
private const val HEADER_BASE_DROP = 0.0037f
