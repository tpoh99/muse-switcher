package com.fallahibagaskara.museswitcher

import android.app.Activity
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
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
    // Theme H (approved by Mas 2026-12-12, modelled on the Smartfren
    // app he showed): magenta header band, clean white body, white
    // cards with a thin grey outline, pink circular icons and solid
    // pink buttons. Bright and cheerful; no HUD boxes or corner ticks
    // (theme E hurt his eyes). Always light.
    val dark: Boolean = false

    val bg = Color.parseColor("#FAFAFC")
    val card = Color.WHITE
    val inputBg = Color.WHITE
    val text = Color.parseColor("#1E1E24")
    val muted = Color.parseColor("#6E6E78")
    val line = Color.parseColor("#E4E4EA")
    val accent = Color.parseColor("#ED005A")
    val accent2 = Color.parseColor("#FF2E88")
    val danger = Color.parseColor("#D81B60")

    // Header gradient: deep magenta -> hot pink.
    val heroStart = Color.parseColor("#C80050")
    val heroEnd = Color.parseColor("#FF2E88")
    // Deep pink for text sitting on white pills.
    val indigo = Color.parseColor("#C4005F")

    /** Quota color by how much is LEFT (iOS AppTheme.quotaColor): red <= 10, orange <= 30, else green. */
    fun quotaColor(remainingPercent: Int): Int = when {
        remainingPercent <= 10 -> Color.parseColor("#FF3B5C")
        remainingPercent <= 30 -> Color.parseColor("#FF7A00")
        else -> Color.parseColor("#00BE96")
    }

    /**
     * Card background, theme H: white rounded card, thin grey outline.
     * [gradient] fills with the magenta gradient (primary buttons);
     * [topStrip] kept for call-site compatibility, draws the gradient
     * strip along the top edge. No corner ticks, no chamfers.
     */
    fun hudDrawable(
        fill: Int = card,
        stroke: Int = line,
        gradient: Boolean = false,
        topStrip: Boolean = false
    ): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val r = dp(20).toFloat()
            val rect = RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            if (gradient) {
                paint.shader = LinearGradient(
                    b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top.toFloat(),
                    accent, Color.parseColor("#B537F2"), Shader.TileMode.CLAMP
                )
            } else {
                paint.shader = null
                paint.color = fill
            }
            paint.style = Paint.Style.FILL
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null
            if (topStrip) {
                canvas.save()
                val clip = Path().apply { addRoundRect(rect, r, r, Path.Direction.CW) }
                canvas.clipPath(clip)
                paint.color = accent
                canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.top + dp(5).toFloat(), paint)
                canvas.restore()
            }
            if (!gradient) {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = dp(1).toFloat()
                paint.color = stroke
                val inset = paint.strokeWidth / 2
                canvas.drawRoundRect(
                    RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset),
                    r, r, paint
                )
                paint.style = Paint.Style.FILL
            }
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Pink-to-purple gradient background for primary buttons/chips. */
    fun gradientRounded(radiusDp: Int = 12): Drawable = hudDrawable(gradient = true)

    /** Plain clean background (theme H). */
    fun gridDrawable(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            paint.color = bg
            canvas.drawRect(bounds, paint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    /** Circular tile background (theme H menu icons). */
    fun hexDrawable(fill: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
    }

    /** Section label, theme H: bold dark text, no monospace. */
    fun monoLabel(s: String, size: Float = 12f, color: Int = text): TextView =
        TextView(activity).apply {
            text = s.removePrefix("// ").lowercase().replaceFirstChar { it.uppercase() }
            textSize = size + 3f; setTextColor(color)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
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
            elevation = dp(2).toFloat()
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
            setStroke(dp(2), Color.WHITE)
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

    /** Quota bar: smooth rounded track with a pink fill. */
    fun quotaBar(remainingPercent: Int): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = Color.parseColor("#FFE0EE")
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
            val w = width * remainingPercent.coerceIn(0, 100) / 100f
            if (w > 0) {
                paint.shader = LinearGradient(0f, 0f, width.toFloat(), 0f,
                    accent, accent2, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), r, r, paint)
                paint.shader = null
            }
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(8)) }

    /** Hero panel: pink-to-purple gradient card, white text. */
    fun heroDrawable(): Drawable = hudDrawable(gradient = true)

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
            setColor(Color.argb(56, 255, 255, 255))
                setStroke(dp(1), Color.argb(140, 255, 255, 255))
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
            setColor(Color.argb(56, 255, 255, 255))
                setStroke(dp(1), Color.argb(140, 255, 255, 255))
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    /** Light-pink circle tile — theme H menu icon. */
    fun gradientTile(glyph: String, sizeDp: Int = 52, glyphSize: Float = 22f, radiusDp: Int = 15): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(accent); textSize = glyphSize
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = hexDrawable(Color.parseColor("#FFF0F8"))
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }

    /** Circle tile with one solid color. */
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
        setTextColor(accent)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#FFF0F8"))
            cornerRadius = dp(12).toFloat()
        }
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** Borderless accent text button, like iOS "Manage". */
    fun textButton(s: String, onClick: () -> Unit): TextView = TextView(activity).apply {
        text = s; textSize = 15f
        setTextColor(accent)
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

    /** Pill toggle switch (Setuju Otomatis), pink when on. */
    fun toggle(on: Boolean, onClick: () -> Unit): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = if (on) accent else Color.parseColor("#E2E8F0")
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
            val cx = if (on) width - r else r
            paint.color = Color.WHITE
            canvas.drawCircle(cx, r, r - dp(3), paint)
        }
    }.apply {
        layoutParams = LinearLayout.LayoutParams(dp(56), dp(32))
        isClickable = true; setOnClickListener { onClick() }
    }

    /** Used-percent bar for Pantau Kuota: pink gradient, red when full. */
    fun usedBar(usedPercent: Int): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            paint.color = Color.parseColor("#FFE0EE")
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, paint)
            val pct = usedPercent.coerceIn(0, 100)
            if (pct > 0) {
                val w = maxOf(height.toFloat(), width * pct / 100f)
                paint.shader = LinearGradient(0f, 0f, width.toFloat(), 0f,
                    if (pct >= 90) Color.parseColor("#DC2626") else Color.parseColor("#B537F2"),
                    accent2, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(0f, 0f, w, height.toFloat()), r, r, paint)
                paint.shader = null
            }
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(10)) }

    /** Avatar: user image (circle-cropped) when set, else initial. */
    fun avatarView(name: String, colorHex: String, avatarFile: String?, sizeDp: Int = 52): View {
        if (avatarFile.isNullOrEmpty()) return avatar(name, colorHex, sizeDp)
        val file = java.io.File(activity.filesDir, "avatars/$avatarFile")
        val bmp = try { BitmapFactory.decodeFile(file.absolutePath) } catch (e: Exception) { null }
            ?: return avatar(name, colorHex, sizeDp)
        return object : View(activity) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
            }
            override fun onDraw(canvas: Canvas) {
                val size = minOf(width, height).toFloat()
                val scale = size / minOf(bmp.width, bmp.height)
                val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                val m = android.graphics.Matrix()
                m.setScale(scale, scale)
                m.postTranslate((size - bmp.width * scale) / 2, (size - bmp.height * scale) / 2)
                shader.setLocalMatrix(m)
                paint.shader = shader
                canvas.drawCircle(size / 2, size / 2, size / 2, paint)
                canvas.drawCircle(size / 2, size / 2, size / 2 - dp(1), ring)
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)) }
    }

    /** Six card gradient themes (slot/deck), theme H family. */
    fun cardThemeDrawable(index: Int, radiusDp: Int = 24): GradientDrawable {
        val pairs = listOf(
            "#ED005A" to "#B537F2", "#FF7A00" to "#ED005A", "#00B4DB" to "#0083B0",
            "#11998E" to "#38EF7D", "#8E2DE2" to "#FF6A00", "#232526" to "#ED005A"
        )
        val (a, b) = pairs[((index % pairs.size) + pairs.size) % pairs.size]
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor(a), Color.parseColor(b))
        ).apply { cornerRadius = dp(radiusDp).toFloat() }
    }

    /** Simple 7-day activity bar chart. */
    fun barChart(values: List<Int>, labels: List<String>): View = object : View(activity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = muted; textSize = dp(11).toFloat(); textAlign = Paint.Align.CENTER
        }
        override fun onDraw(canvas: Canvas) {
            if (values.isEmpty()) return
            val maxV = maxOf(1, values.max())
            val slotW = width.toFloat() / values.size
            val barW = slotW * 0.52f
            val chartH = height - dp(24)
            values.forEachIndexed { i, v ->
                val h = maxOf(dp(4).toFloat(), chartH * v / maxV.toFloat())
                val x = slotW * i + (slotW - barW) / 2
                paint.shader = LinearGradient(0f, 0f, 0f, height.toFloat(),
                    accent2, Color.parseColor("#B537F2"), Shader.TileMode.CLAMP)
                canvas.drawRoundRect(RectF(x, chartH - h, x + barW, chartH.toFloat()),
                    dp(6).toFloat(), dp(6).toFloat(), paint)
                paint.shader = null
                canvas.drawText(labels.getOrElse(i) { "" }, slotW * i + slotW / 2,
                    height - dp(6).toFloat(), textPaint)
                if (v > 0) canvas.drawText(v.toString(), slotW * i + slotW / 2,
                    chartH - h - dp(4), textPaint)
            }
        }
    }.apply { layoutParams = LinearLayout.LayoutParams(match, dp(130)) }

    /** Magenta header band, theme H: gradient, rounded bottom corners. */
    fun magentaBand(): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            paint.shader = LinearGradient(
                b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                heroStart, heroEnd, Shader.TileMode.CLAMP
            )
            val r = dp(28).toFloat()
            val rect = RectF(b.left.toFloat(), b.top - r, b.right.toFloat(), b.bottom.toFloat())
            canvas.drawRoundRect(rect, r, r, paint)
            paint.shader = null
            // Soft white glow top-right, like the reference app.
            paint.shader = RadialGradient(
                b.right.toFloat(), b.top.toFloat(), dp(220).toFloat(),
                Color.argb(52, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            canvas.drawRect(b, paint)
            paint.shader = null
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    /** White circle button with a pink glyph — the "+" on the magenta band. */
    fun whiteCircleButton(glyph: String, sizeDp: Int = 48, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = glyph; gravity = Gravity.CENTER
            setTextColor(accent); textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
            isClickable = true; setOnClickListener { onClick() }
        }

    /** Translucent-white status pill for the magenta band. */
    fun bandPill(s: String): TextView = TextView(activity).apply {
        text = s; textSize = 14f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.argb(56, 255, 255, 255))
            setStroke(dp(1), Color.argb(140, 255, 255, 255))
            cornerRadius = dp(24).toFloat()
        }
        setPadding(dp(16), dp(10), dp(16), dp(10))
    }

    /** Hero-gradient card (iOS summary card): 20dp padding, no stroke. */
    fun heroCard(content: View): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = heroDrawable()
        setPadding(dp(20), dp(20), dp(20), dp(20))
        elevation = 0f
        addView(content)
    }
}
