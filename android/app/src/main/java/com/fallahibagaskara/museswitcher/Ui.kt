package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Programmatic Views UI — no XML layouts, so there are no resource
 * references to get wrong, and dark mode is one palette switch. Visual
 * language follows the iOS redesign: cards, coloured initial avatars,
 * green/orange/red quota bars.
 */
class Ui(val activity: Activity) {
    // Theme E (approved by Mas 2026-12-12): black + pink neon,
    // futuristic robotic HUD. Pure black background, near-black panels,
    // hot pink neon borders/glow, white text for readability. Always
    // dark; the system light/dark setting is deliberately ignored.
    val dark: Boolean = true

    val bg = Color.parseColor("#050509")
    val card = Color.parseColor("#0E0C14")
    val inputBg = Color.parseColor("#0A0812")
    val text = Color.WHITE
    val muted = Color.parseColor("#C9B8D4")
    val line = Color.parseColor("#40263C")
    val accent = Color.parseColor("#FF2E88")
    val accent2 = Color.parseColor("#FF96C8")
    val danger = Color.parseColor("#FF3B5C")

    // Neon gradient: hot pink -> soft pink.
    val heroStart = Color.parseColor("#FF0080")
    val heroEnd = Color.parseColor("#FF5CA8")
    // Deep pink for text sitting on white pills.
    val indigo = Color.parseColor("#C4005F")

    /** Quota color by how much is LEFT (iOS AppTheme.quotaColor): red <= 10, orange <= 30, else green. */
    fun quotaColor(remainingPercent: Int): Int = when {
        remainingPercent <= 10 -> Color.parseColor("#FF3B5C")
        remainingPercent <= 30 -> Color.parseColor("#FF7AB8")
        else -> Color.parseColor("#FF5CA8")
    }

    /**
     * HUD panel background: chamfered (cut) corners, neon pink border,
     * white corner ticks — the robotic panel look of theme E.
     * [gradient] fills with the hot-pink gradient instead of [fill];
     * [topStrip] adds the gradient strip along the top edge (hero).
     */
    fun hudDrawable(
        fill: Int = card,
        stroke: Int = accent,
        gradient: Boolean = false,
        topStrip: Boolean = false
    ): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private fun path(b: android.graphics.Rect): Path {
            val c = dp(14).toFloat()
            return Path().apply {
                moveTo(b.left + c, b.top.toFloat())
                lineTo(b.right.toFloat(), b.top.toFloat())
                lineTo(b.right.toFloat(), b.bottom - c)
                lineTo(b.right - c, b.bottom.toFloat())
                lineTo(b.left.toFloat(), b.bottom.toFloat())
                lineTo(b.left.toFloat(), b.top + c)
                close()
            }
        }
        override fun draw(canvas: Canvas) {
            val b = bounds
            val p = path(b)
            if (gradient) {
                paint.shader = LinearGradient(
                    b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top.toFloat(),
                    heroStart, heroEnd, Shader.TileMode.CLAMP
                )
            } else {
                paint.shader = null
                paint.color = fill
            }
            paint.style = Paint.Style.FILL
            canvas.drawPath(p, paint)
            paint.shader = null
            if (topStrip) {
                canvas.save()
                canvas.clipPath(p)
                paint.shader = LinearGradient(
                    b.left.toFloat(), 0f, b.right.toFloat(), 0f,
                    heroStart, heroEnd, Shader.TileMode.CLAMP
                )
                canvas.drawRect(
                    b.left.toFloat(), b.top.toFloat(),
                    b.right.toFloat(), b.top + dp(5).toFloat(), paint
                )
                paint.shader = null
                canvas.restore()
            }
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat() * 1.5f
            paint.color = stroke
            canvas.drawPath(p, paint)
            // White corner ticks.
            paint.color = Color.WHITE
            paint.strokeWidth = dp(2).toFloat()
            val t = dp(11).toFloat()
            val l = b.left.toFloat(); val tp = b.top.toFloat()
            val r = b.right.toFloat(); val bt = b.bottom.toFloat()
            canvas.drawLine(l, tp + t, l, tp, paint); canvas.drawLine(l, tp, l + t, tp, paint)
            canvas.drawLine(r - t, tp, r, tp, paint); canvas.drawLine(r, tp, r, tp + t, paint)
            canvas.drawLine(l, bt - t, l, bt, paint); canvas.drawLine(l, bt, l + t, bt, paint)
            canvas.drawLine(r - t, bt, r, bt, paint); canvas.drawLine(r, bt - t, r, bt, paint)
            paint.style = Paint.Style.FILL
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Chamfered neon-gradient background for primary buttons/chips. */
    fun gradientRounded(radiusDp: Int = 12): Drawable = hudDrawable(gradient = true)

    /** Black background with a faint pink grid and ambient corner glow. */
    fun gridDrawable(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            paint.shader = null
            paint.color = bg
            canvas.drawRect(b, paint)
            paint.shader = RadialGradient(
                b.right.toFloat(), b.top.toFloat(), dp(340).toFloat(),
                Color.argb(46, 255, 0, 128), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(b, paint)
            paint.shader = RadialGradient(
                b.left.toFloat(), b.bottom.toFloat(), dp(300).toFloat(),
                Color.argb(34, 255, 46, 136), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(b, paint)
            paint.shader = null
            paint.color = Color.argb(20, 255, 46, 136)
            paint.strokeWidth = 1f
            val step = dp(24).toFloat()
            var x = b.left + step
            while (x < b.right) { canvas.drawLine(x, b.top.toFloat(), x, b.bottom.toFloat(), paint); x += step }
            var y = b.top + step
            while (y < b.bottom) { canvas.drawLine(b.left.toFloat(), y, b.right.toFloat(), y, paint); y += step }
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    /** Hexagon tile background with neon border (theme E icons). */
    fun hexDrawable(fill: Int): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX(); val cy = b.exactCenterY()
            val r = minOf(b.width(), b.height()) / 2f - dp(1)
            val p = Path()
            for (i in 0 until 6) {
                val a = Math.toRadians(60.0 * i - 30.0)
                val px = cx + r * Math.cos(a).toFloat()
                val py = cy + r * Math.sin(a).toFloat()
                if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
            }
            p.close()
            paint.style = Paint.Style.FILL
            paint.color = fill
            canvas.drawPath(p, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(1).toFloat() * 1.5f
            paint.color = accent
            canvas.drawPath(p, paint)
            paint.style = Paint.Style.FILL
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Monospace HUD micro-label, e.g. "// ACCOUNTS". */
    fun monoLabel(s: String, size: Float = 12f, color: Int = accent2): TextView =
        TextView(activity).apply {
            text = s; textSize = size; setTextColor(color)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }

    /** "5 min ago", "2 hr ago", "yesterday" — Android mirror of iOS
     *  AppTheme.relativeText (RelativeDateTimeFormatter, short style). */
    fun relativeTime(millis: Long): String {
        val diff = System.currentTimeMillis() - millis
        if (diff < 60_000) return "just now"
        val min = diff / 60_000
        if (min < 60) return "$min min ago"
        val hr = min / 60
        if (hr < 24) return "$hr hr ago"
        val days = hr / 24
        if (days == 1L) return "yesterday"
        return "$days days ago"
    }

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun rounded(fill: Int, radiusDp: Int = 16, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    fun column(vararg children: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        children.forEach { addView(it) }
    }

    fun row(vararg children: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        children.forEach { addView(it) }
    }

    fun lp(
        width: Int = ViewGroup.LayoutParams.MATCH_PARENT,
        height: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(width, height, weight).apply {
        topMargin = dp(top); bottomMargin = dp(bottom)
        marginStart = dp(start); marginEnd = dp(end)
    }

    val wrap: Int get() = ViewGroup.LayoutParams.WRAP_CONTENT
    val match: Int get() = ViewGroup.LayoutParams.MATCH_PARENT

    fun title(s: String, size: Float = 24f): TextView = TextView(activity).apply {
        text = s; textSize = size; setTextColor(this@Ui.text)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    fun label(s: String, size: Float = 15f, color: Int = text, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }

    fun mutedLabel(s: String, size: Float = 13f): TextView = label(s, size, muted)

    fun cardView(content: View, onClick: (() -> Unit)? = null): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = hudDrawable()
            setPadding(dp(16), dp(14), dp(16), dp(14))
            elevation = 0f
            addView(content)
            if (onClick != null) { isClickable = true; setOnClickListener { onClick() } }
        }

    fun button(s: String, primary: Boolean = false, dangerBtn: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            text = s; isAllCaps = false; textSize = 14f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            when {
                primary -> { background = gradientRounded(12); setTextColor(Color.WHITE) }
                dangerBtn -> { background = hudDrawable(stroke = danger); setTextColor(danger) }
                else -> { background = hudDrawable(stroke = line); setTextColor(this@Ui.text) }
            }
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minHeight = dp(42); minimumHeight = dp(42)
            setOnClickListener { onClick() }
        }

    fun chip(s: String, selected: Boolean, onClick: () -> Unit): Button = Button(activity).apply {
        text = s; isAllCaps = false; textSize = 13f
        background = if (selected) gradientRounded(20) else hudDrawable(stroke = line)
        setTextColor(if (selected) Color.WHITE else this@Ui.text)
        setPadding(dp(12), dp(4), dp(12), dp(4))
        minHeight = dp(36); minimumHeight = dp(36)
        setOnClickListener { onClick() }
    }

    fun input(hintText: String, value: String = "", multiline: Boolean = false, minLines: Int = 1): EditText =
        EditText(activity).apply {
            hint = hintText; setText(value)
            textSize = 15f; setTextColor(this@Ui.text); setHintTextColor(muted)
            background = hudDrawable(fill = inputBg, stroke = line)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            if (multiline) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                gravity = Gravity.TOP or Gravity.START
                this.minLines = minLines
            } else {
                inputType = InputType.TYPE_CLASS_TEXT
                isSingleLine = true
            }
        }

    fun check(s: String, checked: Boolean): CheckBox = CheckBox(activity).apply {
        text = s; isChecked = checked; textSize = 15f; setTextColor(this@Ui.text)
        buttonTintList = ColorStateList.valueOf(accent)
    }

    fun avatar(name: String, colorHex: String, sizeDp: Int = 44): TextView = TextView(activity).apply {
        text = name.trim().take(1).uppercase().ifEmpty { "?" }
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        textSize = sizeDp * 0.42f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(try { Color.parseColor(colorHex) } catch (e: Exception) { accent })
            setStroke(dp(2), accent2)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun spacer(h: Int): View = View(activity).apply {
        layoutParams = LinearLayout.LayoutParams(match, dp(h))
    }

    fun scroll(content: View): ScrollView = ScrollView(activity).apply {
        background = gridDrawable()
        isFillViewport = true
        addView(content)
    }

    fun page(vararg children: View): ScrollView {
        val col = column(*children)
        col.setPadding(dp(18), dp(18), dp(18), dp(32))
        return scroll(col)
    }

    /** Quota bar: segmented robot-battery blocks, neon pink. */
    fun quotaBar(remainingPercent: Int): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val segments = 16
            val gap = dp(3).toFloat()
            val segW = (width - gap * (segments - 1)) / segments
            val skew = dp(3).toFloat()
            val lit = (remainingPercent.coerceIn(0, 100) * segments + 99) / 100
            for (i in 0 until segments) {
                val x = i * (segW + gap)
                paint.color = if (i < lit) accent else line
                val p = Path().apply {
                    moveTo(x + skew, 0f)
                    lineTo(x + segW + skew, 0f)
                    lineTo(x + segW, height.toFloat())
                    lineTo(x, height.toFloat())
                    close()
                }
                canvas.drawPath(p, paint)
            }
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(9)) }

    /** Hero panel: black HUD card, neon border, gradient top strip. */
    fun heroDrawable(): Drawable = hudDrawable(topStrip = true)

    /** White label for use on the hero gradient (alpha 217 = iOS white 85%). */
    fun whiteLabel(s: String, size: Float = 15f, alpha: Int = 255, bold: Boolean = false): TextView =
        TextView(activity).apply {
            text = s; textSize = size
            setTextColor(Color.argb(alpha, 255, 255, 255))
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }

    /** White capsule button with indigo text — the "Open" pill on the iOS summary card. */
    fun whitePillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f; gravity = Gravity.CENTER
        setTextColor(indigo)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.WHITE)
            cornerRadius = dp(20).toFloat()
        }
        setPadding(dp(14), dp(7), dp(14), dp(7))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white capsule with white text — the "↻ Quota" pill on the iOS summary card. */
    fun ghostPillButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 12f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.argb(40, 255, 46, 136))
                setStroke(dp(1), accent)
            cornerRadius = dp(20).toFloat()
        }
        setPadding(dp(12), dp(7), dp(12), dp(7))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Translucent-white circle icon, like the bolt badge on the iOS summary card. */
    fun ghostCircle(glyph: String, sizeDp: Int = 36, glyphSize: Float = 16f): TextView = TextView(activity).apply {
        text = glyph; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); textSize = glyphSize
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(40, 255, 46, 136))
                setStroke(dp(1), accent)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** Hexagon tile with neon border — theme E icon. */
    fun gradientTile(glyph: String, sizeDp: Int = 52, glyphSize: Float = 22f, radiusDp: Int = 15): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = glyphSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = hexDrawable(Color.parseColor("#2A051A"))
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Hexagon tile with one solid color and neon border. */
    fun colorTile(glyph: String, colorHex: String, sizeDp: Int = 36, glyphSize: Float = 18f, radiusDp: Int = 9): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); textSize = glyphSize
            background = hexDrawable(
                try { Color.parseColor(colorHex) } catch (e: Exception) { accent }
            )
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Small grey capsule with the count in it, like the "Accounts (N)" badge on iOS. */
    fun countPill(s: String): TextView = TextView(activity).apply {
        text = s; textSize = 12f; gravity = Gravity.CENTER
        setTextColor(accent2)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#2A051A"))
            setStroke(dp(1), accent)
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** Borderless accent text button, like iOS "Manage". */
    fun textButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f
        setTextColor(accent2)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        isClickable = true; setOnClickListener { onClick() }
    }

    fun hairline(color: Int): View = View(activity).apply {
        setBackgroundColor(color)
        layoutParams = LinearLayout.LayoutParams(match, dp(1))
    }

    /** The white 25% divider inside the hero card on iOS. */
    fun dividerWhite(): View = hairline(Color.argb(64, 255, 255, 255))

    /** Hero-gradient card (iOS summary card): 20dp padding, no stroke. */
    fun heroCard(content: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = heroDrawable()
        setPadding(dp(20), dp(20), dp(20), dp(20))
        elevation = 0f
        addView(content)
    }
}
