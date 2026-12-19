package com.slimdash.satellite

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The message of [OnScreenMessage] over the dashboard: the page is dimmed and the message is shown in a card in
 * the middle. Touching anywhere closes it.
 */
class MessageView(context: Context) : FrameLayout(context) {
    private val title = TextView(context)
    private val text = TextView(context)
    private val card = LinearLayout(context)

    init {
        val dp = resources.displayMetrics.density
        setBackgroundColor(0xB0000000.toInt())
        isClickable = true // the page underneath gets no touch
        setOnClickListener { OnScreenMessage.clear("touched") }

        card.orientation = LinearLayout.VERTICAL
        card.background = GradientDrawable().apply {
            setColor(0xF0202124.toInt())
            cornerRadius = 16 * dp
        }
        val pad = (28 * dp).toInt()
        card.setPadding(pad, pad, pad, (20 * dp).toInt())

        title.setTextColor(Color.WHITE)
        title.textSize = 30f
        title.setTypeface(title.typeface, Typeface.BOLD)
        title.gravity = Gravity.CENTER
        text.setTextColor(0xFFE8EAED.toInt())
        text.textSize = 24f
        text.gravity = Gravity.CENTER
        text.setLineSpacing(0f, 1.15f)
        val hint = TextView(context).apply {
            setTextColor(0xFF9AA0A6.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setText(R.string.message_touch_to_close)
        }

        card.addView(title)
        // A long message scrolls inside the card.
        card.addView(ScrollView(context).apply { addView(text) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = (12 * dp).toInt() })
        card.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = (16 * dp).toInt() })
        addView(card, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // The card takes at most 80 % of the width and 85 % of the height.
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        (card.layoutParams as LayoutParams).let { it.width = (w * 0.8f).toInt() }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (card.measuredHeight > h * 0.85f) {
            card.measure(MeasureSpec.makeMeasureSpec((w * 0.8f).toInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((h * 0.85f).toInt(), MeasureSpec.EXACTLY))
        }
    }

    fun show(message: OnScreenMessage.Message) {
        title.text = message.title
        title.visibility = if (message.title.isEmpty()) GONE else VISIBLE
        text.text = message.text
        text.visibility = if (message.text.isEmpty()) GONE else VISIBLE
    }
}
