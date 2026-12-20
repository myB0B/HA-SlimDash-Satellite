package com.slimdash.satellite

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Small view helpers shared by the setup assistant and the local menu (plain views: no AndroidX on Android 4.4). */
object Ui {
    fun dp(context: Context, v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun column(context: Context, padDp: Int = 20) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(context, padDp)
        setPadding(p, p, p, p)
    }

    fun title(context: Context, text: CharSequence) = TextView(context).apply {
        this.text = text
        textSize = 24f
        setPadding(0, 0, 0, dp(context, 8))
    }

    fun text(context: Context, text: CharSequence, sizeSp: Float = 16f) = TextView(context).apply {
        this.text = text
        textSize = sizeSp
        setPadding(0, dp(context, 6), 0, dp(context, 6))
    }

    fun field(context: Context, hint: CharSequence, value: String, type: Int = InputType.TYPE_CLASS_TEXT) =
        EditText(context).apply {
            this.hint = hint
            setText(value)
            setSingleLine(true)
            inputType = type // after setSingleLine, which would show the digits of a PIN
        }

    fun button(context: Context, text: CharSequence, onClick: () -> Unit) = Button(context).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    fun ViewGroup.addFull(v: View, topDp: Int = 4): View {
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(context, topDp)
        })
        return v
    }

    /** Puts a dialog with a number to type at the top: some tablets have a floating keypad that would hide the field. */
    fun atTop(dialog: android.app.Dialog) {
        dialog.window?.setGravity(Gravity.TOP)
    }

    /** QR code of a text, black on white with its quiet zone. */
    fun qrCode(text: String, size: Int): Bitmap {
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) for (x in 0 until matrix.width) {
            pixels[y * matrix.width + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.RGB_565)
    }

    fun copy(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    fun open(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    /** Asks for a new PIN twice; [done] gets it, or null when the field was left empty (no PIN). */
    fun askNewPin(activity: Activity, done: (String?) -> Unit) {
        val layout = column(activity, 20)
        val pin = field(activity, activity.getString(R.string.pin_new), "", PIN_INPUT)
        val again = field(activity, activity.getString(R.string.pin_again), "", PIN_INPUT)
        layout.addFull(text(activity, activity.getString(R.string.pin_help), 14f))
        layout.addFull(pin)
        layout.addFull(again)
        AlertDialog.Builder(activity)
            .setTitle(R.string.pin_title)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val p = pin.text.toString()
                when {
                    p.isEmpty() && again.text.isEmpty() -> done(null)
                    !Settings.isValidPin(p) -> toast(activity, R.string.pin_invalid)
                    p != again.text.toString() -> toast(activity, R.string.pin_mismatch)
                    else -> done(p)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    const val PIN_INPUT = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD

    fun toast(context: Context, res: Int) = Toast.makeText(context, res, Toast.LENGTH_LONG).show()

    fun centered(v: TextView) = v.apply { gravity = Gravity.CENTER_HORIZONTAL }
}

/** MIUI keeps apps from starting by themselves (boot, restart) unless "Autostart" is allowed for them. */
object Miui {
    val isMiui: Boolean get() = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)

    /** MIUI's own app operation for "Autostart" (not part of Android, read through reflection). */
    private const val OP_AUTO_START = 10008

    /** true / false, or null when it cannot be read. */
    fun autostartAllowed(context: Context): Boolean? = try {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE)
        val m = ops.javaClass.getMethod("checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java)
        (m.invoke(ops, OP_AUTO_START, context.applicationInfo.uid, context.packageName) as Int) == 0
    } catch (e: Throwable) {
        null
    }

    fun openAutostartSettings(activity: Activity) {
        val autostart = Intent().setComponent(ComponentName(
            "com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"
        ))
        if (!Ui.open(activity, autostart)) {
            Ui.open(activity, Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + activity.packageName)))
        }
    }
}
