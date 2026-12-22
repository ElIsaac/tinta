package dev.spenmouse

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import android.widget.ImageView

// Tema oscuro glassmorphism. Todo token visual y de animacion vive aqui.
const val C_BG = 0xFF090B10.toInt() // fondo del area tactil
const val C_SURFACE = 0xFF141821.toInt() // hojas y dialogos solidos
const val C_SURFACE_2 = 0xFF1E2432.toInt() // tarjetas
const val C_BORDER = 0xFF2B3245.toInt()
const val C_GLASS = 0xCC111622.toInt() // ~80% opacidad: contraste >= 7:1 incluso sobre fondo blanco
const val C_GLASS_PILL = 0xB8111622.toInt() // ~72% para la capsula colapsada
const val C_GLASS_BORDER = 0x30FFFFFF // borde superior/exterior luminoso 1dp
const val C_GLASS_BORDER_ACTIVE = 0x88818CF8.toInt()
const val C_BTN_IDLE = 0x16FFFFFF // boton translucido sobre cristal
const val C_TEXT = 0xFFEEF1F7.toInt()
const val C_MUTED = 0xFFA3AEBF.toInt()
const val C_PRIMARY = 0xFF818CF8.toInt()
const val C_PRIMARY_BG = 0x476366F1
const val C_OK = 0xFF34D399.toInt()
const val C_WARN = 0xFFF59E0B.toInt()
private const val C_RIPPLE = 0x38FFFFFF

const val TARGET_DP = 48 // objetivo tactil minimo de Android (accesibilidad)
const val GAP_DP = 8
private const val RADIUS_DP = 12f
const val ANIM_ENTER_MS = 200L
const val ANIM_EXIT_MS = 140L

fun Context.rounded(color: Int, radiusDp: Float = RADIUS_DP): Drawable = GradientDrawable().apply {
    cornerRadius = radiusDp * resources.displayMetrics.density
    setColor(color)
}

/** Superficie flotante de cristal oscuro con borde fino luminoso de 1dp. */
fun Context.glassPanel(radiusDp: Float = 18f, fill: Int = C_GLASS, stroke: Int = C_GLASS_BORDER): Drawable =
    GradientDrawable().apply {
        val dp = resources.displayMetrics.density
        cornerRadius = radiusDp * dp
        setColor(fill)
        setStroke((1f * dp).toInt().coerceAtLeast(1), stroke)
    }

/** Fondo comun de botones sobre cristal: hit area completa de 48dp, pastilla visual elegante con 4dp de aire. */
fun Context.keyBackground(): Drawable {
    val dp = resources.displayMetrics.density
    val inset = (4f * dp).toInt()
    val strokeW = (1f * dp).toInt().coerceAtLeast(1)
    val selected = GradientDrawable().apply {
        cornerRadius = 11f * dp
        setColor(C_PRIMARY_BG)
        setStroke(strokeW, C_GLASS_BORDER_ACTIVE)
    }
    val idle = GradientDrawable().apply {
        cornerRadius = 11f * dp
        setColor(C_BTN_IDLE)
    }
    val states = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_selected), selected)
        addState(intArrayOf(), idle)
    }
    val mask = rounded(C_TEXT, 11f)
    return InsetDrawable(RippleDrawable(ColorStateList.valueOf(C_RIPPLE), states, mask), inset)
}

/** Transicion suave de entrada/salida respetando animaciones reducidas del sistema. */
fun View.animateOverlay(show: Boolean, slideYDp: Float = -12f) {
    animate().cancel()
    val dy = slideYDp * resources.displayMetrics.density
    if (!ValueAnimator.areAnimatorsEnabled()) {
        visibility = if (show) View.VISIBLE else View.GONE
        alpha = if (show) 1f else 0f
        translationY = 0f
        return
    }
    if (show) {
        if (visibility != View.VISIBLE) {
            alpha = 0f
            translationY = dy
            visibility = View.VISIBLE
        }
        animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(ANIM_ENTER_MS)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction(null)
            .start()
    } else {
        if (visibility != View.VISIBLE) return
        animate()
            .alpha(0f)
            .translationY(dy)
            .setDuration(ANIM_EXIT_MS)
            .setInterpolator(DecelerateInterpolator(1.4f))
            .withEndAction {
                visibility = View.GONE
                translationY = 0f
            }
            .start()
    }
}

private val KEY_COLORS = ColorStateList(
    arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
    intArrayOf(C_PRIMARY, C_TEXT),
)

/** Algo que queda encendido o apagado (modos y modificadores). */
interface Toggle {
    var isOn: Boolean
}

/** Tecla con texto (Esc, Tab, Ctrl...). Con [onChange] es un interruptor; con [onTap], una pulsacion. */
class TextKey(context: Context, text: String, label: String, onTap: (() -> Unit)? = null, private val onChange: ((Boolean) -> Unit)? = null) :
    android.widget.TextView(context), Toggle {
    override var isOn = false
        set(value) {
            if (field == value) return
            field = value
            isSelected = value
            stateDescription = if (value) "activado" else "desactivado"
            onChange?.invoke(value)
        }

    init {
        val dp = resources.displayMetrics.density
        val padX = (14f * dp).toInt()
        this.text = text
        textSize = 12f
        maxLines = 1
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        gravity = android.view.Gravity.CENTER
        minWidth = (TARGET_DP * dp).toInt()
        minHeight = (TARGET_DP * dp).toInt()
        setPadding(padX, 0, padX, 0)
        setTextColor(KEY_COLORS)
        background = context.keyBackground()
        contentDescription = label
        tooltipText = label
        if (onChange != null) stateDescription = "desactivado"
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (onChange != null) isOn = !isOn else onTap?.invoke()
        }
    }
}

/** Boton de icono de 48dp: pastilla translucida, onda al presionar, nombre accesible y tooltip. */
open class IconButton(context: Context, icon: Int, label: String, onTap: (() -> Unit)? = null) : ImageButton(context) {
    init {
        background = context.keyBackground()
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER
        imageTintList = KEY_COLORS
        contentDescription = label
        tooltipText = label
        if (onTap != null) setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onTap()
        }
    }
}

/** Boton de icono con estado: encendido cambia fondo, borde y color, y se anuncia a lectores de pantalla. */
class IconToggle(context: Context, icon: Int, label: String, private val onChange: (Boolean) -> Unit) :
    IconButton(context, icon, label), Toggle {
    override var isOn = false
        set(value) {
            if (field == value) return
            field = value
            isSelected = value
            stateDescription = if (value) "activado" else "desactivado"
            onChange(value)
        }

    init {
        stateDescription = "desactivado"
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            isOn = !isOn
        }
    }
}
