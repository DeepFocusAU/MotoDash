// SplitScreen.kt - map app (MotoNav or Google Maps) on top, minimalist tacho strip on the
// bottom DashConfig.SPLIT_STRIP_FRACTION of the screen.
//
// Android's own split screen can't do this: on the Note 10 its divider only snaps to 50/50 or
// about 60/40, and an app can't close it. So the dash lays its strip over the bottom of the screen
// as an overlay window, and the map app runs full screen under it (Dash.MapApp.popup = false), or
// in a Samsung pop-up window sized to fit above it (popup = true). MotoNav is told the strip's
// height (launch extra and broadcast, see DashStrip in MotoNav) and keeps its controls above it. A foreground service keeps the Bluetooth link and the phone GPS
// running while the map app is in front.
package com.husky701.dash

import android.app.Activity
import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager

object SplitScreen {
    private const val TAG = "SplitScreen"
    private var strip: DashView? = null
    private var stripParams: WindowManager.LayoutParams? = null

    val showing get() = strip != null

    fun installedPackage(ctx: Context, app: Dash.MapApp): String? =
        app.packages.firstOrNull { ctx.packageManager.getLaunchIntentForPackage(it) != null }

    /** Every map app package, so appliance mode can let them run in lock task. */
    val allPackages: List<String> get() = Dash.MapApp.entries.flatMap { it.packages }

    /**
     * Opens the map app full screen with the tacho strip over the bottom of the screen.
     * Returns null when it worked, or a short message for the dash to show.
     */
    fun open(activity: Activity, dash: Dash, app: Dash.MapApp, brightness: Float): String? {
        val pkg = installedPackage(activity, app) ?: return "${app.label} NOT INSTALLED"
        if (!Settings.canDrawOverlays(activity)) {
            // one-off: Settings > Apps > MotoDash > Appear on top (provision.ps1 does it by adb)
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${activity.packageName}")))
            }
            return "ALLOW 'APPEAR ON TOP'"
        }
        stripHidden = false   // opening the map from the dash always brings the strip back
        if (strip == null) showStrip(activity, dash, brightness) else setExpanded(activity, false)
        val intent = activity.packageManager.getLaunchIntentForPackage(pkg)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val opts = ActivityOptions.makeBasic()
        if (app.popup) {
            opts.setLaunchBounds(mapBounds(activity))
            addCap(activity)
        } else {
            // Full screen, under the strip: no pop-up, so no handle bar to cover either.
            // An app last shown in a pop-up reopens in it until it's restarted (or the phone is).
            removeCap(activity)
            intent.putExtra(MOTONAV_EXTRA_STRIP_PX, stripHeight(activity))
            intent.putExtra(MOTONAV_EXTRA_STRIP_HIDDEN, false)
        }
        intent.putExtra(MOTONAV_EXTRA_LOW_POWER, lowPower)
        return runCatching { activity.startActivity(intent, opts.toBundle()); null }
            .getOrElse { Log.w(TAG, "open $pkg failed", it); setExpanded(activity, true); "${app.label} WON'T OPEN" }
    }

    /**
     * The dash's Map page: the map app full screen on its own, no strip (and no swapping to
     * another map app). The foreground service keeps Bluetooth, GPS and the dash's models running
     * behind it; Back in the map app comes back to the dash.
     */
    fun openMapPage(activity: Activity, app: Dash.MapApp): String? {
        val pkg = installedPackage(activity, app) ?: return "${app.label} NOT INSTALLED"
        if (strip != null) hideStrip(activity)
        val intent = activity.packageManager.getLaunchIntentForPackage(pkg)!!
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MOTONAV_EXTRA_STRIP_PX, 0)        // MotoNav: no strip, use the whole screen
            .putExtra(MOTONAV_EXTRA_LOW_POWER, lowPower)
        val ctx = activity.applicationContext
        val svc = Intent(ctx, StripService::class.java)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc) else ctx.startService(svc)
        return runCatching { activity.startActivity(intent); null }
            .getOrElse { Log.w(TAG, "open $pkg failed", it); ctx.stopService(svc); "${app.label} WON'T OPEN" }
    }

    // MotoNav's side of the strip handshake (au.motonav.app.DashStrip).
    private const val MOTONAV_PKG = "au.motonav.app"
    private const val MOTONAV_ACTION_STRIP = "au.motonav.app.action.DASH_STRIP"
    private const val MOTONAV_EXTRA_STRIP_PX = "au.motonav.app.extra.DASH_STRIP_PX"
    // MotoNav's side of L/Power (au.motonav.app.LowPower): dark map and fewer frames.
    private const val MOTONAV_ACTION_LOW_POWER = "au.motonav.app.action.LOW_POWER"
    private const val MOTONAV_EXTRA_LOW_POWER = "au.motonav.app.extra.LOW_POWER_ON"
    // Handlebar remote: in the mini-split the map is in front, so a remote press on the strip overlay
    // is forwarded to MotoNav to act on (zoom etc.) instead of being handled by the dash.
    private const val MOTONAV_ACTION_REMOTE = "au.motonav.app.action.REMOTE"
    private const val MOTONAV_EXTRA_REMOTE_INPUT = "au.motonav.app.extra.REMOTE_INPUT"

    fun forwardRemoteToMotoNav(ctx: Context, input: RemoteInput) {
        runCatching {
            ctx.sendBroadcast(Intent(MOTONAV_ACTION_REMOTE).setPackage(MOTONAV_PKG)
                .putExtra(MOTONAV_EXTRA_REMOTE_INPUT, input.name))
        }
    }

    /** The dash's L/Power, sent to MotoNav with every launch and whenever it changes. */
    var lowPower = false
        private set

    fun setLowPower(ctx: Context, on: Boolean) {
        lowPower = on
        runCatching {
            ctx.sendBroadcast(Intent(MOTONAV_ACTION_LOW_POWER).setPackage(MOTONAV_PKG).putExtra(MOTONAV_EXTRA_LOW_POWER, on))
        }
    }
    /** Sent with the height: the rider hid the strip from MotoNav. Its presence also tells MotoNav it can ask. */
    private const val MOTONAV_EXTRA_STRIP_HIDDEN = "au.motonav.app.extra.DASH_STRIP_HIDDEN"
    /** Sent with the height: the dash's screen brightness (0..1, night dimming included; -1 = the phone's own).
     *  MotoNav uses it while the strip is hidden, when the strip's window no longer sets it (Damien, 2026-12-14). */
    private const val MOTONAV_EXTRA_BRIGHTNESS = "au.motonav.app.extra.DASH_BRIGHTNESS"
    private var brightness = -1f

    // MotoNav asks the dash to hide or show the strip (its tab at the bottom of the map).
    const val ACTION_STRIP_VISIBLE = "com.husky701.dash.action.STRIP_VISIBLE"
    const val EXTRA_VISIBLE = "com.husky701.dash.extra.VISIBLE"
    /** MotoNav asks, when it comes to the front, whether the strip is up. No answer = no strip. */
    const val ACTION_STRIP_QUERY = "com.husky701.dash.action.STRIP_QUERY"

    /**
     * Tells MotoNav how much of the bottom of the screen the strip covers (0 = none), and whether
     * the rider has hidden it. Hidden, the height is still sent, so MotoNav knows the dash is there.
     */
    private fun tellMotoNav(ctx: Context, px: Int) {
        runCatching {
            ctx.sendBroadcast(Intent(MOTONAV_ACTION_STRIP).setPackage(MOTONAV_PKG)
                .putExtra(MOTONAV_EXTRA_STRIP_PX, px)
                .putExtra(MOTONAV_EXTRA_STRIP_HIDDEN, px > 0 && stripHidden)
                .putExtra(MOTONAV_EXTRA_BRIGHTNESS, brightness))
        }
    }

    /** The rider hid the strip from MotoNav for a full-screen map. Its window stays (1 px, see-through, untouchable). */
    var stripHidden = false
        private set

    private val visibilityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_STRIP_QUERY -> if (strip != null && !expanded) tellMotoNav(context, stripHeight(context))
                ACTION_STRIP_VISIBLE -> setStripVisible(context, intent.getBooleanExtra(EXTRA_VISIBLE, true))
            }
        }
    }
    private var receiverOn = false

    /** Hides the strip (MotoNav gets the whole screen) or brings it back. Only while it is a strip. */
    fun setStripVisible(ctx: Context, visible: Boolean) {
        if (strip == null || expanded) return
        if (stripHidden == !visible) { tellMotoNav(ctx, stripHeight(ctx)); return }
        stripHidden = !visible
        setExpanded(ctx, false)
    }

    private val stripHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var showAgain: Runnable? = null

    /** Hides the strip for [ms], then brings it back (swipe down on the strip). */
    fun hideStripFor(ctx: Context, ms: Long) {
        val app = ctx.applicationContext
        setStripVisible(app, false)
        showAgain?.let { stripHandler.removeCallbacks(it) }
        if (ms <= 0) { showAgain = null; return }  // stays hidden until the map app asks for it back
        showAgain = Runnable { showAgain = null; setStripVisible(app, true) }.also { stripHandler.postDelayed(it, ms) }
    }

    /** The strip's height in px. Worked out once (the dash is portrait only), so a broadcast receiver's
     *  plain context never has to ask the window manager for the screen size. */
    private var stripPx = 0
    private fun stripHeight(ctx: Context): Int {
        if (stripPx == 0) stripPx = (screenHeight(ctx) * DashConfig.SPLIT_STRIP_FRACTION).toInt()
        return stripPx
    }

    /**
     * Back to the full dash. The map app's pop-up window stays on top of every app (nothing an
     * app can call will close or shrink it), so the dash comes back in the overlay window instead:
     * it grows from the strip to full screen, over the map. The map app keeps running behind it.
     */
    fun close(activity: Activity) {
        if (strip != null) { setExpanded(activity, true); return }
        runCatching {
            activity.startActivity(Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }.onFailure { Log.w(TAG, "return to dash failed", it) }
    }

    /** Full dash in the overlay, over whatever is covering the activity (a map pop-up). */
    fun cover(activity: Activity, dash: Dash, brightness: Float) {
        if (strip == null) showStrip(activity, dash, brightness)
        setExpanded(activity, true)
    }

    /** The overlay shows the full dash (true) or the strip (false). */
    var expanded = false
        private set

    /** The strip is up (the map is in front). */
    val stripMode get() = strip != null && !expanded

    /** True for the overlay's own view, which draws the dash; the activity behind draws nothing. */
    fun isOverlay(v: DashView) = v === strip

    /** While a text box is open the overlay lets go of the keyboard, or the typing would go to it. */
    fun yieldFocus(ctx: Context, yield: Boolean) {
        textBox = yield
        mapHasFocus = false
        setFocus(ctx, !yield)
    }

    /** One of our text boxes is open (it has the keyboard). */
    private var textBox = false
    /** The strip let go of focus so the map app can type (the rider touched the map). */
    private var mapHasFocus = false

    /**
     * The strip holds focus to keep the status and navigation bars hidden, but then the map app
     * behind can't get the keyboard. So a touch on the map hands focus to it, and a touch on the
     * strip takes it back (and hides the bars again).
     */
    private fun onStripTouch(ctx: Context, e: android.view.MotionEvent) {
        if (expanded || textBox) return
        val outside = e.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE
        if (outside && !mapHasFocus) { mapHasFocus = true; setFocus(ctx, false) }
        else if (!outside && e.actionMasked == android.view.MotionEvent.ACTION_DOWN && mapHasFocus) { mapHasFocus = false; setFocus(ctx, true) }
    }

    private fun setFocus(ctx: Context, focus: Boolean) {
        val yield = !focus
        val v = strip ?: return
        val lp = stripParams ?: return
        if (stripHidden && !expanded) return   // a hidden strip keeps out of the way
        // ALT_FOCUSABLE_IM with NOT_FOCUSABLE puts the strip under the keyboard instead of over it
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        lp.flags = if (yield) lp.flags or f else lp.flags and f.inv()
        runCatching { ctx.applicationContext.getSystemService(WindowManager::class.java).updateViewLayout(v, lp) }
        if (!yield && Build.VERSION.SDK_INT >= 30) v.post {
            v.windowInsetsController?.hide(android.view.WindowInsets.Type.systemBars())
        }
    }

    private fun setExpanded(ctx: Context, full: Boolean) {
        val v = strip ?: return
        val lp = stripParams ?: return
        expanded = full
        mapHasFocus = false
        if (full) stripHidden = false   // the full dash always shows; the strip comes back after it
        val hide = !full && stripHidden
        lp.height = when {
            full -> WindowManager.LayoutParams.MATCH_PARENT
            hide -> 1                              // hidden: a 1 px see-through window, nothing drawn
            else -> stripHeight(ctx)
        }
        lp.alpha = if (hide) 0f else 1f
        v.visibility = if (hide) android.view.View.INVISIBLE else android.view.View.VISIBLE
        if (!full) tellMotoNav(ctx, stripHeight(ctx))
        // The overlay takes focus so it can hide the status and navigation bars, in both the full
        // dash and the strip. Touching the map still works, and the bars stay hidden.
        // Hidden, it takes no touches and no focus: MotoNav (full screen) hides the bars itself.
        val off = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        lp.flags = lp.flags and off.inv()
        if (hide) lp.flags = lp.flags or off
        if (textBox) lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (Build.VERSION.SDK_INT >= 30) {
            // The strip stays pinned to the bottom edge even when the navigation bar is swiped in:
            // the map above was sized for that edge, and a strip that moved up would cover its buttons.
            lp.fitInsetsTypes = 0
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        v.compact = !full
        stripDash?.compact = !full
        cap?.visibility = if (full) android.view.View.GONE else android.view.View.VISIBLE
        runCatching { ctx.applicationContext.getSystemService(WindowManager::class.java).updateViewLayout(v, lp) }
        if (!hide && Build.VERSION.SDK_INT >= 30) v.post {
            v.windowInsetsController?.let { c ->
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(android.view.WindowInsets.Type.systemBars())
            }
        }
    }

    private var stripDash: Dash? = null

    private fun screenHeight(ctx: Context): Int {
        val wm = ctx.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.bounds.height()
               else ctx.resources.displayMetrics.heightPixels
    }

    /**
     * The space above the strip, for the map app's window. Launching with bounds puts the map app
     * in a Samsung pop-up (freeform) window of that size. Samsung keeps a pop-up below the status
     * bar's height even when the bar is hidden (asked for 0, it moves the window down and keeps
     * its height), so the window starts there and the cap overlay covers the strip above it.
     */
    fun mapBounds(activity: Activity): Rect {
        val h = screenHeight(activity)
        val w = activity.resources.displayMetrics.widthPixels
        var top = 0
        if (Build.VERSION.SDK_INT >= 30) {
            val ins = activity.windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars())
            top = ins.top
        }
        // Samsung won't put a pop-up above the status bar (it moves it down, keeping the height)
        // The system bars are hidden in split, so the strip is at the very bottom of the screen.
        return Rect(0, top, w, h - (h * DashConfig.SPLIT_STRIP_FRACTION).toInt())
    }

    private fun showStrip(activity: Activity, dash: Dash, brightness: Float) {
        if (strip != null) return
        this.brightness = brightness
        val ctx = activity.applicationContext
        val wm = ctx.getSystemService(WindowManager::class.java)
        val screenH = if (Build.VERSION.SDK_INT >= 30) wm.maximumWindowMetrics.bounds.height()
                      else ctx.resources.displayMetrics.heightPixels
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (screenH * DashConfig.SPLIT_STRIP_FRACTION).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.BOTTOM
            screenBrightness = brightness
            title = "MotoDash tacho strip"
        }
        val v = DashView(ctx, dash).apply { compact = true }
        v.setOnTouchListener { _, e -> onStripTouch(ctx, e); e.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE }
        mapHasFocus = false
        textBox = false
        stripHidden = false
        if (!receiverOn) {
            val filter = IntentFilter(ACTION_STRIP_VISIBLE).apply { addAction(ACTION_STRIP_QUERY) }
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(visibilityReceiver, filter, Context.RECEIVER_EXPORTED)
                else ctx.registerReceiver(visibilityReceiver, filter)
                receiverOn = true
            }.onFailure { Log.w(TAG, "strip receiver failed", it) }
        }
        wm.addView(v, lp)
        strip = v
        stripParams = lp
        stripDash = dash
        expanded = false
        dash.compact = true
        setExpanded(activity, false)
        val svc = Intent(ctx, StripService::class.java)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc) else ctx.startService(svc)
    }

    private var cap: android.view.View? = null

    private fun removeCap(ctx: Context) {
        val c = cap ?: return
        runCatching { ctx.applicationContext.getSystemService(WindowManager::class.java).removeView(c) }
        cap = null
    }

    /**
     * A thin bar over the status bar and the pop-up's handle bar. It takes the touches there, so
     * the map window can't be dragged, resized, minimised or closed from its handle bar. The strip
     * does the same along the bottom edge; the sides are the screen edges.
     */
    private fun addCap(activity: Activity) {
        cap?.let { it.visibility = if (expanded) android.view.View.GONE else android.view.View.VISIBLE; return }
        val ctx = activity.applicationContext
        var top = 0
        if (Build.VERSION.SDK_INT >= 30) top = activity.windowManager.currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars()).top
        val h = top + (16 * ctx.resources.displayMetrics.density).toInt()     // status bar + handle bar
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP
            title = "MotoDash map cap"
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        val v = android.view.View(ctx).apply {
            setBackgroundColor(android.graphics.Color.rgb(12, 16, 18))
            setOnTouchListener { _, _ -> true }
        }
        runCatching { ctx.getSystemService(WindowManager::class.java).addView(v, lp); cap = v }
            .onFailure { Log.w(TAG, "cap failed", it) }
    }

    fun hideStrip(ctx: Context) {
        val v = strip ?: return
        val app = ctx.applicationContext
        runCatching { app.getSystemService(WindowManager::class.java).removeView(v) }
        removeCap(app)
        stripHidden = false
        tellMotoNav(app, 0)
        if (receiverOn) { runCatching { app.unregisterReceiver(visibilityReceiver) }; receiverOn = false }
        strip = null
        stripParams = null
        stripDash = null
        expanded = false
        app.stopService(Intent(app, StripService::class.java))
    }

    fun setBrightness(ctx: Context, level: Float) {
        brightness = level
        val v = strip ?: return
        if (!expanded) tellMotoNav(ctx.applicationContext, stripHeight(ctx))
        val lp = stripParams ?: return
        lp.screenBrightness = level
        runCatching { ctx.applicationContext.getSystemService(WindowManager::class.java).updateViewLayout(v, lp) }
    }
}

/** Keeps the dash's Bluetooth and GPS running while the map app is in front. */
class StripService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        val b = if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("strip", "Tacho strip", NotificationManager.IMPORTANCE_MIN))
            Notification.Builder(this, "strip")
        } else @Suppress("DEPRECATION") Notification.Builder(this)
        val n = b.setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("MotoDash")
            .setContentText("Dash running behind the map")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else startForeground(1, n)
        return START_NOT_STICKY
    }
}
