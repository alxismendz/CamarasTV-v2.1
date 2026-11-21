package org.camarastv

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Paleta de la app (tema oscuro, pensado para TV). */
object Pal {
    val BG = Color.parseColor("#0B0F14")
    val SURFACE = Color.parseColor("#151B23")
    val SURFACE2 = Color.parseColor("#1E2733")
    val STROKE = Color.parseColor("#283241")
    val ACCENT = Color.parseColor("#3D9BFF")
    val OK = Color.parseColor("#22C3A6")
    val WARN = Color.parseColor("#F5A524")
    val DANGER = Color.parseColor("#FF4D4F")
    val TEXT = Color.parseColor("#E9EEF4")
    val MUTED = Color.parseColor("#8B97A6")
    val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

/** Rectángulo redondeado. */
fun Context.rounded(color: Int, radiusDp: Int = 12, strokeColor: Int = 0, strokeDp: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(color)
        setCornerRadius(dp(radiusDp).toFloat())
        if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }

/** Fondo que se ilumina al recibir el foco del control remoto. */
fun Context.focusBg(normal: Int, focused: Int = Pal.SURFACE2, radiusDp: Int = 12, normalStroke: Int = 0): StateListDrawable =
    StateListDrawable().apply {
        val on = rounded(focused, radiusDp, Pal.ACCENT, 2)
        addState(intArrayOf(android.R.attr.state_focused), on)
        addState(intArrayOf(android.R.attr.state_pressed), on)
        addState(intArrayOf(), if (normalStroke != 0) rounded(normal, radiusDp, normalStroke, 1) else rounded(normal, radiusDp))
    }

/** Pequeño "zoom" al enfocar, como en los launchers de Android TV. */
fun View.focusZoom(scale: Float = 1.04f) {
    setOnFocusChangeListener { v, has ->
        v.animate().scaleX(if (has) scale else 1f).scaleY(if (has) scale else 1f).setDuration(120).start()
        v.elevation = if (has) 8f * v.resources.displayMetrics.density else 0f
    }
}

enum class BtnStyle { PRIMARY, SECONDARY }

private fun Context.tinted(icon: Int, color: Int): Drawable? =
    if (icon == 0) null else getDrawable(icon)?.mutate()?.apply {
        setTint(color)
        val s = dp(20)
        setBounds(0, 0, s, s)
    }

/** Botón para TV: grande, redondeado, con ícono opcional y zoom al enfocarse. */
fun Context.tvButton(text: String, icon: Int = 0, style: BtnStyle = BtnStyle.SECONDARY, onClick: () -> Unit): Button =
    Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        typeface = Pal.MEDIUM
        setTextColor(Color.WHITE)
        background = if (style == BtnStyle.PRIMARY) focusBg(Pal.ACCENT, Color.parseColor("#5AAEFF"))
        else focusBg(Pal.SURFACE, Pal.SURFACE2, normalStroke = Pal.STROKE)
        setPadding(dp(16), dp(10), dp(18), dp(10))
        minHeight = dp(44); minimumHeight = dp(44)
        minWidth = 0; minimumWidth = 0
        stateListAnimator = null
        tinted(icon, Color.WHITE)?.let { setCompoundDrawables(it, null, null, null); compoundDrawablePadding = dp(10) }
        isFocusable = true
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setOnClickListener { onClick() }
        focusZoom()
    }

/** Compatibilidad con llamadas anteriores. */
fun Context.tvButton(text: String, onClick: () -> Unit): Button = tvButton(text, 0, BtnStyle.SECONDARY, onClick)

fun Context.label(text: String, sizeSp: Float = 16f, color: Int = Pal.TEXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) typeface = Pal.MEDIUM
        setLineSpacing(0f, 1.1f)
    }

/** Etiqueta tipo "píldora" para estados (● GRABANDO, ONVIF, SIN AUDIO…). */
fun Context.chip(text: String, color: Int, solid: Boolean = false): TextView = TextView(this).apply {
    this.text = text
    textSize = 11.5f
    typeface = Pal.MEDIUM
    letterSpacing = 0.04f
    setTextColor(if (solid) Color.WHITE else color)
    background = rounded(if (solid) color else withAlpha(color, 0x33), 20)
    setPadding(dp(9), dp(3), dp(9), dp(3))
}

fun Context.chipRow(chips: List<Pair<String, Int>>): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    chips.forEach { (t, c) ->
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.rightMargin = dp(6)
        addView(chip(t, c), lp)
    }
}

/** Cabecera de pantalla: insignia con ícono, título, subtítulo y acciones a la derecha. */
fun Context.header(title: String, subtitle: View?, vararg actions: View): LinearLayout {
    val bar = LinearLayout(this)
    bar.orientation = LinearLayout.HORIZONTAL
    bar.gravity = Gravity.CENTER_VERTICAL
    bar.setPadding(dp(20), dp(14), dp(20), dp(14))
    bar.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Pal.SURFACE, Pal.BG))

    val badge = ImageView(this)
    badge.setImageDrawable(tinted(R.drawable.ic_cam, Color.WHITE))
    badge.background = rounded(Pal.ACCENT, 12)
    badge.setPadding(dp(9), dp(9), dp(9), dp(9))
    bar.addView(badge, LinearLayout.LayoutParams(dp(42), dp(42)))

    val col = LinearLayout(this)
    col.orientation = LinearLayout.VERTICAL
    col.addView(label(title, 21f, Pal.TEXT, bold = true))
    subtitle?.let { col.addView(it) }
    val clp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    clp.leftMargin = dp(14)
    bar.addView(col, clp)

    actions.forEach { v ->
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.leftMargin = dp(10)
        bar.addView(v, lp)
    }
    return bar
}

fun Context.topBar(title: String, vararg actions: View): LinearLayout = header(title, null, *actions)

fun Context.vlp(marginTop: Int = 8): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = dp(marginTop)
    }

fun Context.sectionTitle(text: String): TextView = label(text.uppercase(), 12f, Pal.ACCENT, bold = true).apply {
    letterSpacing = 0.12f
    setPadding(dp(4), 0, 0, 0)
}

/** Tarjeta de contenido. */
fun Context.card(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Pal.SURFACE, 14, Pal.STROKE, 1)
    setPadding(dp(16), dp(14), dp(16), dp(14))
}

/** Fila de ajuste: nombre a la izquierda, valor a la derecha, enfocable. */
fun Context.settingRow(name: String, value: String, onClick: () -> Unit): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    background = focusBg(Pal.SURFACE, Pal.SURFACE2, 12, Pal.STROKE)
    setPadding(dp(18), dp(14), dp(18), dp(14))
    isFocusable = true
    isClickable = true
    addView(label(name, 16f), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    addView(label(value, 15f, Pal.ACCENT, bold = true).apply { gravity = Gravity.END })
    addView(label("  ›", 18f, Pal.MUTED))
    setOnClickListener { onClick() }
    focusZoom(1.015f)
}

/** Datos de una fila de lista. */
class Row(val title: String, val subtitle: String, val chips: List<Pair<String, Int>> = emptyList(), val icon: Int = 0)

/** Fila tipo tarjeta: ícono, título, subtítulo y chips. */
fun Context.rowView(r: Row): View {
    val box = LinearLayout(this)
    box.orientation = LinearLayout.HORIZONTAL
    box.gravity = Gravity.CENTER_VERTICAL
    box.background = rounded(Pal.SURFACE, 14, Pal.STROKE, 1)
    box.setPadding(dp(16), dp(12), dp(16), dp(12))
    if (r.icon != 0) {
        val iv = ImageView(this)
        iv.setImageDrawable(tinted(r.icon, Pal.ACCENT))
        iv.background = rounded(withAlpha(Pal.ACCENT, 0x26), 10)
        iv.setPadding(dp(8), dp(8), dp(8), dp(8))
        val lp = LinearLayout.LayoutParams(dp(40), dp(40))
        lp.rightMargin = dp(14)
        box.addView(iv, lp)
    }
    val col = LinearLayout(this)
    col.orientation = LinearLayout.VERTICAL
    col.addView(label(r.title, 17f, Pal.TEXT, bold = true))
    if (r.subtitle.isNotEmpty()) col.addView(label(r.subtitle, 13f, Pal.MUTED), vlp(2))
    if (r.chips.isNotEmpty()) col.addView(chipRow(r.chips), vlp(8))
    box.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    return box
}

/** Adaptador de filas tipo tarjeta para ListView. */
class RowAdapter(ctx: Context) : ArrayAdapter<Row>(ctx, android.R.layout.simple_list_item_1, mutableListOf()) {
    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = context.rowView(getItem(position)!!)

    fun set(rows: List<Row>) {
        clear()
        rows.forEach { add(it) }
        notifyDataSetChanged()
    }
}

/** ListView con estilo de la app (selector redondeado sobre las tarjetas). */
fun Context.styledList(): ListView = ListView(this).apply {
    itemsCanFocus = false
    setPadding(dp(16), dp(4), dp(16), dp(16))
    clipToPadding = false
    divider = null
    dividerHeight = dp(8)
    selector = getDrawable(R.drawable.list_sel)
    setDrawSelectorOnTop(true)
}

/** Pantalla vacía con ícono, mensaje y una acción principal. */
fun Context.emptyState(icon: Int, title: String, subtitle: String, action: Button?): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER
    val iv = ImageView(context)
    iv.setImageDrawable(tinted(icon, Pal.ACCENT))
    iv.background = rounded(withAlpha(Pal.ACCENT, 0x22), 40)
    iv.setPadding(dp(22), dp(22), dp(22), dp(22))
    addView(iv, LinearLayout.LayoutParams(dp(88), dp(88)))
    addView(label(title, 22f, Pal.TEXT, bold = true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
    addView(label(subtitle, 15f, Pal.MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    action?.let { addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(22) }) }
}
