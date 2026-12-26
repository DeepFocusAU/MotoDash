package com.husky701.dash

import android.content.Context
import android.view.KeyEvent

/** The five controls on a handlebar Bluetooth remote. The wheel reports up/down as two keys. */
enum class RemoteInput { SCROLL_UP, SCROLL_DOWN, PUSH, BACK, NEXT }

/**
 * Maps a handlebar remote's key codes to the five controls, stored in the app's prefs. These remotes
 * present to Android as a Bluetooth keyboard/media device, and the exact codes vary by model and mode,
 * so they are learned on the phone (Diagnostics > REMOTE, hold to set up). Defaults are the usual codes.
 *
 * On the full dash: Back/Next change page, the wheel push opens the map split. In the map split MotoDash
 * is not focused, so MotoNav handles the remote there. [learnStep] is the current capture step, or null.
 */
object DashRemote {
    const val KEY_ENABLED = "remote_on"

    val defaults = mapOf(
        RemoteInput.SCROLL_UP to KeyEvent.KEYCODE_VOLUME_UP,
        RemoteInput.SCROLL_DOWN to KeyEvent.KEYCODE_VOLUME_DOWN,
        RemoteInput.PUSH to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        RemoteInput.BACK to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        RemoteInput.NEXT to KeyEvent.KEYCODE_MEDIA_NEXT,
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dash", Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean(KEY_ENABLED, false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()

    fun code(ctx: Context, input: RemoteInput): Int =
        prefs(ctx).getInt("remote_code_${input.name}", defaults.getValue(input))

    fun setCode(ctx: Context, input: RemoteInput, code: Int) =
        prefs(ctx).edit().putInt("remote_code_${input.name}", code).apply()

    fun resetCodes(ctx: Context) {
        val e = prefs(ctx).edit()
        RemoteInput.entries.forEach { e.remove("remote_code_${it.name}") }
        e.apply()
    }

    /** The control assigned to [code], or null. KEYCODE_BACK is never matched, so system Back still works. */
    fun inputFor(ctx: Context, code: Int): RemoteInput? {
        if (code == KeyEvent.KEYCODE_BACK) return null
        return RemoteInput.entries.firstOrNull { code(ctx, it) == code }
    }

    /** Non-null while the "set up buttons" capture is running: the index into RemoteInput.entries. */
    @Volatile
    var learnStep: Int? = null
}
