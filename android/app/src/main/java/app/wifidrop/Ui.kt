package app.wifidrop

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Tiny view helpers so the app needs no extra libraries. */
fun Activity.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun Activity.screen(): Pair<ScrollView, LinearLayout> {
    actionBar?.hide()   // our own big title replaces the system one
    val column = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }
    val scroll = ScrollView(this).apply {
        addView(column)
        // Edge-to-edge (Android 15+): keep content clear of the status/navigation bars.
        setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
    }
    setContentView(scroll)
    return scroll to column
}

fun Activity.text(s: CharSequence, sizeSp: Float = 15f, bold: Boolean = false, secondary: Boolean = false) =
    TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (secondary) alpha = 0.7f
        setPadding(0, dp(4), 0, dp(4))
    }

fun Activity.button(label: String, onClick: () -> Unit) = Button(this).apply {
    text = label
    isAllCaps = false
    setOnClickListener { onClick() }
}

fun Activity.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(16), dp(12), dp(16), dp(12))
    background = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(0x142F6FED)
    }
    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
}

/** A row with a title/subtitle on the left and an optional button on the right. */
fun Activity.row(title: String, subtitle: String, action: View? = null): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(6), 0, dp(6))
        val texts = LinearLayout(this@row).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 16f, bold = true))
            addView(text(subtitle, 13f, secondary = true))
        }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        action?.let { addView(it) }
    }

fun Activity.toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

/** Asks for the 6-digit PIN shown on the Mac and pairs in the background. */
fun Activity.promptPair(mac: MacDevice, onPaired: (Peer) -> Unit) {
    val input = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER
        filters = arrayOf(InputFilter.LengthFilter(6))
        hint = "6-digit PIN"
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
    }
    val box = LinearLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) }
    AlertDialog.Builder(this)
        .setTitle("Pair with ${mac.name}")
        .setMessage("On the Mac, click the WifiDrop menu-bar icon → “Pair new phone”, then type the PIN shown.")
        .setView(box)
        .setPositiveButton("Pair") { _, _ ->
            val pin = input.text.toString().trim()
            Thread {
                val result = runCatching { Client.pair(this, mac, pin) }
                runOnUiThread {
                    result.onSuccess { toast("Paired with ${it.name}"); onPaired(it) }
                        .onFailure { toast("Pairing failed: ${it.message}") }
                }
            }.start()
        }
        .setNegativeButton("Cancel", null)
        .show()
    input.requestFocus()
}
