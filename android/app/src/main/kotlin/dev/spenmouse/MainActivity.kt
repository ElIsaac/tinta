package dev.spenmouse

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.graphics.drawable.GradientDrawable
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView

private const val WS_RETRY_MS = 800L // la lista viaja por UDP sin reintento: se pide una segunda vez si no llega
private const val IME_SETTLE_MS = 250L // el teclado anima su altura: se espera a que termine
private const val KEY_LEFT = "\uE001"
private const val KEY_RIGHT = "\uE002"
private const val KEY_UP = "\uE003"
private const val KEY_DOWN = "\uE004"
private const val KEY_ESC = "\uE005"
private const val KEY_TAB = "\t"
private const val CLIP_PULL = "\uE028"
private const val CLIP_BEGIN = "\uE029"
private const val CLIP_END = "\uE02A"
private const val CLIP_MAX = 60_000 // caracteres
private const val KEY_COPY = "\uE026"
private const val KEY_PASTE = "\uE027"
private const val SET_SCALE = "\uE024"
private const val MOBILE_SCALE = 200 // porcentaje: mas zoom para tocar con el dedo
private const val SCALE_SETTLE_MS = 400L // margen para que la escala llegue antes de pedir el video otra vez
private const val MOD_BASE = 0xE010 // pares abajo/arriba: Super, Ctrl, Alt, Shift
private const val LIST_WORKSPACES = "\uE021"
private const val LEND_ID = "\uE022"
private const val LEND_WINDOW = "\uE023"
private const val SCREEN_OFF = "\uE02F"
private const val ZOOM_MAX = 6f
private const val ZOOM_DP = 150f // recorrido del dedo en la franja para acercar e veces

class MainActivity : Activity() {
    private lateinit var statusDot: View
    private lateinit var pillDot: View
    private lateinit var statusName: TextView
    private lateinit var statusState: TextView
    private lateinit var hintTitle: TextView
    private lateinit var hintBody: TextView
    private lateinit var hint: View
    private lateinit var fieldRow: View
    private lateinit var keysDeck: View
    private lateinit var bar: View
    private lateinit var showBar: View
    private lateinit var pad: PadView
    private lateinit var field: KeyField
    private lateinit var keyboardToggle: IconToggle
    private lateinit var bellToggle: IconToggle
    private lateinit var pinToggle: IconToggle
    private lateinit var screenOffToggle: IconToggle
    private lateinit var keysToggle: TextKey
    private lateinit var video: SurfaceView
    private lateinit var stage: FrameLayout
    private var screen: Screen? = null
    private var surfaceReady = false
    private var zoom = 1f
    private var vw = 0
    private var vh = 0
    private var imeH = 0
    private var safeBottom = 0
    private var safeLeft = 0
    private var safeRight = 0
    private var imeWasOpen = false
    private var lastTapX = 0.5f
    private var lastTapY = 0.5f
    private var autoZoomPending = false
    private val resize = Runnable { if (screen != null) syncScreen() }
    private var mobile = false
    private var notifSync = false
    private var keepMonitor = false
    private var screenOff = false
    private var clipStamp = 0L // marca de tiempo del portapapeles del telefono ya sincronizado
    private val mods = ArrayList<Toggle>() // Super, Ctrl, Alt, Shift: se sueltan solos tras la siguiente tecla
    private lateinit var wifiLock: WifiManager.WifiLock
    private var pairing: Pairing? = null
    private var link: Link? = null
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // El teclado tapa la parte baja del pad en vez de reacomodarlo: su tamano fisico va en HELLO.
        // RESIZE sin ajuste del decor: nada se redimensiona, pero llegan los insets del teclado.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        wifiLock = (getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "spenmouse:pad")

        val dp = resources.displayMetrics.density
        val target = (TARGET_DP * dp).toInt()
        val gap = (GAP_DP * dp).toInt()
        fun label(size: Float, color: Int) = TextView(this).apply {
            textSize = size
            setTextColor(color)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }

        // Estado: punto de color + nombre + texto, para que no dependa solo del color.
        val dotSize = (9f * dp).toInt()
        statusDot = View(this)
        pillDot = View(this)
        statusName = label(13f, C_TEXT).apply {
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            maxWidth = (104f * dp).toInt()
        }
        statusState = label(11f, C_MUTED).apply {
            maxWidth = (104f * dp).toInt()
        }
        val status = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(gap, 0, gap, 0)
            addView(statusDot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = gap })
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(statusName)
                addView(statusState)
            })
        }

        field = KeyField(this) { typed(it) }.apply {
            background = glassPanel(14f, C_GLASS, C_GLASS_BORDER_ACTIVE)
            setTextColor(C_TEXT)
            setHintTextColor(C_MUTED)
            minHeight = target
            setPadding(2 * gap, 0, 2 * gap, 0)
            elevation = 8f * dp
        }
        // Un modificador queda sostenido hasta la siguiente tecla (o hasta volver a tocarlo): sirve con mouse.
        fun modCode(i: Int, on: Boolean) = (MOD_BASE + 2 * i + if (on) 0 else 1).toChar().toString()
        fun mod(i: Int, name: String) = TextKey(this, name, name, onChange = { on -> link?.sendText(modCode(i, on)) })
        val superButton = mod(0, "Super")
        val ctrl = mod(1, "Ctrl")
        val alt = mod(2, "Alt")
        val shift = mod(3, "Shift")
        mods += listOf(superButton, ctrl, alt, shift)
        fun arrow(name: String, key: String, turn: Float) =
            IconButton(this, R.drawable.ic_arrow, name) { typed(key) }.apply { rotation = turn }
        fun LinearLayout.addIcon(v: View) = addView(v, LinearLayout.LayoutParams(target, target))
        fun LinearLayout.addKey(v: View) = addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, target))

        // Barra principal: 1 sola fila compacta flotante de cristal oscuro (nunca redimensiona el video).
        // El teclado vive como boton flotante en la esquina inferior derecha para acceso directo con el pulgar.
        val fabSize = (52f * dp).toInt()
        keyboardToggle = IconToggle(this@MainActivity, R.drawable.ic_keyboard, "Teclado", ::showKeyboard).apply {
            background = glassPanel(18f, C_GLASS, C_GLASS_BORDER)
            elevation = 10f * dp
        }
        bellToggle = IconToggle(this@MainActivity, R.drawable.ic_bell, "Sincronizar notificaciones", ::setNotifSync)
        pinToggle = IconToggle(this@MainActivity, R.drawable.ic_pin, "Mantener monitor en segundo plano (sin video)", ::setKeepMonitor)
        screenOffToggle = IconToggle(this@MainActivity, R.drawable.ic_screen_off, "Apagar pantalla de la PC (el teclado físico la enciende)", ::setScreenOff)
        keysToggle = TextKey(this@MainActivity, "Fn", "Teclas rápidas y modificadores", onChange = ::showKeysDeck)
        val actionsStrip = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addIcon(IconToggle(this@MainActivity, R.drawable.ic_screen, "Pantalla", ::showScreen))
            addIcon(pinToggle)
            addIcon(screenOffToggle)
            addIcon(IconToggle(this@MainActivity, R.drawable.ic_touch, "Modo móvil: tocar directo y más zoom", ::setMobile))
            addIcon(IconButton(this@MainActivity, R.drawable.ic_workspace, "Workspaces", ::askWorkspaces))
            addIcon(bellToggle)
            addKey(keysToggle)
            addIcon(IconButton(this@MainActivity, R.drawable.ic_link, "Emparejar", ::askUri))
            addIcon(IconButton(this@MainActivity, R.drawable.ic_chevron, "Ocultar controles") { barVisible(false) })
        }
        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(actionsStrip)
        }
        val mainDock = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glassPanel(18f)
            elevation = 8f * dp
            setPadding(gap / 2, gap / 4, gap / 2, gap / 4)
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(View(this@MainActivity).apply { setBackgroundColor(C_GLASS_BORDER) }, LinearLayout.LayoutParams((1f * dp).toInt().coerceAtLeast(1), (22f * dp).toInt()).apply { marginEnd = gap / 2 })
            addView(actionsScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        // Sub-barra desplegable de teclas rapidas y modificadores (oculta por defecto: 0 espacio desperdiciado).
        val quickKeysRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addKey(TextKey(this@MainActivity, "Esc", "Escape", onTap = { typed(KEY_ESC) }))
            addKey(TextKey(this@MainActivity, "Tab", "Tabulador", onTap = { typed(KEY_TAB) }))
            addKey(superButton)
            addKey(ctrl)
            addKey(alt)
            addKey(shift)
            addIcon(arrow("Flecha izquierda", KEY_LEFT, 0f))
            addIcon(arrow("Flecha abajo", KEY_DOWN, 270f))
            addIcon(arrow("Flecha arriba", KEY_UP, 90f))
            addIcon(arrow("Flecha derecha", KEY_RIGHT, 180f))
            addKey(TextKey(this@MainActivity, "Copiar", "Copiar la selección en la laptop", onTap = { typed(KEY_COPY) }))
            addKey(TextKey(this@MainActivity, "Pegar", "Pegar en la laptop", onTap = { typed(KEY_PASTE) }))
        }
        keysDeck = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = glassPanel(16f)
            elevation = 6f * dp
            setPadding(gap / 2, gap / 4, gap / 2, gap / 4)
            visibility = View.GONE
            addView(quickKeysRow)
        }

        // Capsula flotante minimalista cuando la barra esta oculta: punto de estado + abrir controles.
        val pillChevron = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron)
            rotation = 180f
            imageTintList = android.content.res.ColorStateList.valueOf(C_TEXT)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        showBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = glassPanel(24f, C_GLASS_PILL)
            elevation = 8f * dp
            minimumHeight = target
            setPadding(2 * gap, 0, gap + gap / 2, 0)
            contentDescription = "Mostrar controles"
            tooltipText = "Mostrar controles"
            visibility = View.GONE
            addView(pillDot, LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = gap })
            addView(pillChevron, LinearLayout.LayoutParams((20f * dp).toInt(), (20f * dp).toInt()))
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                barVisible(true)
            }
        }

        pad = PadView(this).apply {
            contentDescription = "Área táctil"
            absolute = { mobile && video.visibility == View.VISIBLE }
            absRect = ::videoRect
            onViewport = { scaleFactor, dx, dy ->
                zoom = (zoom * scaleFactor).coerceIn(1f, ZOOM_MAX)
                applyZoom(dx, dy)
            }
            onAbsTap = { nx, ny ->
                lastTapX = nx.coerceIn(0f, 1f)
                lastTapY = ny.coerceIn(0f, 1f)
            }
            setBackgroundColor(0) // el fondo y la guia viven en el stage, debajo
            // Franjas = lo que el video sin zoom no cubre: izquierda/arriba acerca, derecha/abajo mueve.
            barAt = { x, y ->
                val r = videoRect()
                val visH = (stage.height - imeH).coerceAtLeast(1)
                if (video.visibility != View.VISIBLE || (r.width() >= stage.width && r.height() >= visH)) 0
                else if (x < r.left || y < r.top) 1 else if (x > r.right || y > r.bottom) 2 else 0
            }
            onBar = { mode, dx, dy ->
                if (mode == 1) zoom = (zoom * kotlin.math.exp(-dy / (ZOOM_DP * dp))).coerceIn(1f, ZOOM_MAX)
                applyZoom(if (mode == 2) dx else 0f, if (mode == 2) dy else 0f)
            }
        }
        video = SurfaceView(this).apply {
            visibility = View.GONE
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) {
                    surfaceReady = true
                    syncScreen()
                }

                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(h: SurfaceHolder) {
                    surfaceReady = false
                    syncScreen()
                }
            })
        }
        // Guia del area vacia: va debajo del pad, asi no intercepta toques.
        hintTitle = label(16f, C_MUTED).apply { gravity = Gravity.CENTER }
        hintBody = label(13f, C_MUTED).apply {
            gravity = Gravity.CENTER
            maxLines = 5
            setLineSpacing(0f, 1.4f)
            setPadding(0, gap, 0, 0)
        }
        hint = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(4 * gap, 0, 4 * gap, 0)
            addView(hintTitle)
            addView(hintBody)
        }
        // El video va detras del pad: los gestos siguen llegando al PadView igual que sin video.
        // stage ocupa siempre el 100% de la pantalla: mostrar u ocultar controles jamas redimensiona el video.
        stage = FrameLayout(this).apply {
            setBackgroundColor(C_BG)
            addView(hint)
            addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(pad)
        }
        // Giro (o cualquier cambio real de pantalla): se pide el video otra vez con el tamano nuevo.
        // Va por layout y no por onConfigurationChanged, que en este telefono no llego al girar.
        stage.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) stage.post {
                vw = 0
                video.layoutParams = video.layoutParams.apply {
                    width = FrameLayout.LayoutParams.MATCH_PARENT
                    height = FrameLayout.LayoutParams.MATCH_PARENT
                }
                syncScreen()
            }
        }
        fieldRow = FrameLayout(this).apply {
            visibility = View.GONE
            addView(field, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        val overlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(mainDock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(keysDeck, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = gap })
        }
        bar = overlayBar

        val root = FrameLayout(this).apply {
            addView(stage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            addView(showBar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
            addView(fieldRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            addView(keyboardToggle, FrameLayout.LayoutParams(fabSize, fabSize, Gravity.BOTTOM or Gravity.END))
        }
        setContentView(root)

        fun updateBottomControls() {
            val b = maxOf(imeH, safeBottom) + gap
            (keyboardToggle.layoutParams as FrameLayout.LayoutParams).setMargins(safeLeft, gap, safeRight, b)
            keyboardToggle.requestLayout()
            (fieldRow.layoutParams as FrameLayout.LayoutParams).setMargins(safeLeft, gap, safeRight + fabSize + gap, b)
            fieldRow.requestLayout()
        }

        // Los controles flotantes respetan el recorte de la camara; el area tactil y video llegan a todos los bordes.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val c = insets.displayCutout
            safeLeft = gap + (c?.safeInsetLeft ?: 0)
            val safeT = gap + (c?.safeInsetTop ?: 0)
            safeRight = gap + (c?.safeInsetRight ?: 0)
            safeBottom = c?.safeInsetBottom ?: 0
            bar.setPadding(safeLeft, safeT, safeRight, 0)
            (showBar.layoutParams as FrameLayout.LayoutParams).setMargins(safeLeft, safeT, safeRight, gap)
            showBar.requestLayout()
            updateBottomControls()
            insets
        }

        // Con el teclado abierto el video se acomoda en el espacio que queda arriba y la barra de texto sube con el teclado.
        window.decorView.setOnApplyWindowInsetsListener { v, insets ->
            val h = insets.getInsets(WindowInsets.Type.ime()).bottom
            if (h != imeH) {
                imeH = h
                if (h > 0) imeWasOpen = true
                else if (imeWasOpen) {
                    imeWasOpen = false
                    if (keyboardToggle.isOn) keyboardToggle.isOn = false
                }
                updateBottomControls()
                fitVideo()
                if (h > 0 && zoom > 1f) focusTapAboveKeyboard()
                // El monitor del telefono se encoge a lo que queda visible sobre el teclado: las
                // ventanas se reacomodan ahi y se ve completo lo que se escribe, sin zoom.
                stage.removeCallbacks(resize)
                stage.postDelayed(resize, IME_SETTLE_MS)
            }
            v.onApplyWindowInsets(insets)
        }

        val p = getPreferences(MODE_PRIVATE)
        val key = p.getString("key", null)
        if (key != null) pairing = Pairing(
            p.getString("host", "")!!, p.getInt("port", DEFAULT_PORT), key, p.getString("name", "")!!,
            p.getString("alt", "")!!.split(',').filter { it.isNotEmpty() },
        )
        notifSync = p.getBoolean("notif_sync", false)
        keepMonitor = p.getBoolean("keep_monitor", false)
        NotifBridge.enabled = notifSync
        NotifBridge.keepMonitor = keepMonitor
        if (notifSync) bellToggle.isOn = true
        if (keepMonitor) pinToggle.isOn = true
        NotifBridge.onKeepMonitorChanged = { on ->
            runOnUiThread {
                keepMonitor = on
                if (pinToggle.isOn != on) pinToggle.isOn = on
            }
        }
        showStatus(false)
        handleIntent(intent)
    }

    private fun showKeyboard(on: Boolean) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        keyboardToggle.background = glassPanel(
            18f,
            if (on) C_PRIMARY_BG else C_GLASS,
            if (on) C_GLASS_BORDER_ACTIVE else C_GLASS_BORDER,
        )
        fieldRow.animateOverlay(on, 12f)
        if (on) {
            field.requestFocus()
            field.post { imm.showSoftInput(field, 0) }
        } else {
            imm.hideSoftInputFromWindow(field.windowToken, 0)
            field.reset()
        }
    }

    private fun showKeysDeck(on: Boolean) {
        keysDeck.animateOverlay(on, -8f)
    }

    /** Modo movil: toque directo sobre el video y monitor con mas zoom. Modo mouse: todo relativo. */
    private fun setMobile(on: Boolean) {
        mobile = on
        if (on) {
            autoZoomPending = true
            maybeAutoZoom()
        } else {
            autoZoomPending = false
            zoom = 1f
            applyZoom(0f, 0f)
        }
        link?.sendText(SET_SCALE + (if (on) MOBILE_SCALE else 0) + ";")
        stage.removeCallbacks(resize)
        stage.postDelayed(resize, SCALE_SETTLE_MS)
    }

    // Portapapeles compartido. Android solo deja leerlo con la app al frente: al volver a ella se manda
    // lo copiado en el telefono, o si no cambio, se pide lo de la laptop.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val l = link ?: return
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val d = cm.primaryClipDescription // la descripcion no dispara el aviso de "pegado"
        val stamp = d?.timestamp ?: 0L
        if (d != null && stamp != clipStamp && d.hasMimeType("text/*")) {
            clipStamp = stamp
            // sin caracteres de uso privado: en el flujo de texto son ordenes para la laptop
            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty().filter { it !in '\uE000'..'\uF8FF' }.take(CLIP_MAX)
            if (text.isNotEmpty()) {
                l.sendText(CLIP_BEGIN + text + CLIP_END)
                return
            }
        }
        l.sendText(CLIP_PULL)
    }

    private fun setPhoneClipboard(text: String) {
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newPlainText("laptop", text))
        clipStamp = cm.primaryClipDescription?.timestamp ?: 0L
    }

    private fun barVisible(visible: Boolean) {
        bar.animateOverlay(visible, -14f)
        showBar.animateOverlay(!visible, -10f)
    }

    private fun typed(s: String) {
        link?.sendText(s)
        mods.forEach { it.isOn = false }
    }

    /** Ajuste con bandas dentro del area libre del pad (lo que no tapa el teclado). */
    private fun fitVideo() {
        if (vw == 0) return
        val k = minOf(stage.width.toFloat() / vw, (stage.height - imeH).coerceAtLeast(1).toFloat() / vh)
        video.layoutParams = (video.layoutParams as FrameLayout.LayoutParams).apply {
            width = (vw * k).toInt()
            height = (vh * k).toInt()
            gravity = if (imeH > 0) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        }
        video.post {
            if (autoZoomPending) maybeAutoZoom() else applyZoom(0f, 0f)
            if (imeH > 0 && zoom > 1f) focusTapAboveKeyboard()
        }
    }

    private var wsDialog: android.app.Dialog? = null
    private var wsPending = false

    private fun askWorkspaces() {
        wsPending = true
        typed(LIST_WORKSPACES)
        stage.postDelayed({ if (wsPending) typed(LIST_WORKSPACES) }, WS_RETRY_MS)
    }

    private fun showWorkspaces(list: String) {
        if (!wsPending) return // respuesta repetida del reintento
        wsPending = false
        wsDialog?.dismiss()
        wsDialog = showWorkspacePanel(
            parseWorkspaces(list), video.visibility == View.VISIBLE, stage.width,
            onWorkspace = { typed(LEND_ID + it.id + ";") },
            onWindow = { typed(LEND_WINDOW + it.addr + ";") },
        )
    }

    private fun videoRect(): android.graphics.Rect {
        val cx = (video.left + video.right) / 2f + video.translationX
        val cy = (video.top + video.bottom) / 2f + video.translationY
        val hw = video.width * video.scaleX / 2f
        val hh = video.height * video.scaleY / 2f
        return android.graphics.Rect((cx - hw).toInt(), (cy - hh).toInt(), (cx + hw).toInt(), (cy + hh).toInt())
    }

    private fun maybeAutoZoom() {
        if (!mobile || video.visibility != View.VISIBLE || vw <= 0 || vh <= 0 || video.height <= 0) return
        if (stage.width >= stage.height || vw <= vh || zoom > 1.05f) return
        val target = minOf((stage.height - imeH).coerceAtLeast(1).toFloat() / video.height.toFloat(), 2.2f).coerceIn(1.5f, 2.2f)
        zoom = target
        applyZoom(0f, 0f)
        autoZoomPending = false
    }

    private fun focusTapAboveKeyboard() {
        if (video.width <= 0 || video.height <= 0 || zoom <= 1f) return
        val visH = (stage.height - imeH).coerceAtLeast(1).toFloat()
        val cy = (video.top + video.bottom) / 2f
        video.translationX = (0.5f - lastTapX) * video.width * zoom
        video.translationY = (visH / 2f - cy) + (0.5f - lastTapY) * video.height * zoom
        applyZoom(0f, 0f)
    }

    private fun applyZoom(dx: Float, dy: Float) {
        video.scaleX = zoom
        video.scaleY = zoom
        if (video.width <= 0 || video.height <= 0 || zoom <= 1f) {
            video.translationX = 0f
            video.translationY = 0f
            return
        }
        val visH = (stage.height - imeH).coerceAtLeast(1).toFloat()
        val maxX = ((video.width * zoom - stage.width) / 2f).coerceAtLeast(0f)
        val scaledH = video.height * zoom
        val cy = (video.top + video.bottom) / 2f
        val minY: Float
        val maxY: Float
        if (scaledH <= visH) {
            // Con el teclado abierto y Gravity.TOP, evita recortar la parte superior del video al escalar.
            val baseY = if (imeH > 0) scaledH / 2f - cy else 0f
            minY = baseY
            maxY = baseY
        } else {
            minY = visH - scaledH / 2f - cy
            maxY = scaledH / 2f - cy
        }
        video.translationX = (video.translationX + dx).coerceIn(-maxX, maxX)
        video.translationY = (video.translationY + dy).coerceIn(minY, maxY)
    }

    private fun showScreen(on: Boolean) {
        zoom = 1f
        vw = 0
        applyZoom(0f, 0f)
        hint.visibility = if (on) View.GONE else View.VISIBLE
        video.layoutParams = video.layoutParams.apply {
            width = FrameLayout.LayoutParams.MATCH_PARENT
            height = FrameLayout.LayoutParams.MATCH_PARENT
        }
        video.visibility = if (on) View.VISIBLE else View.GONE // crea o destruye la Surface -> syncScreen
    }

    /** El video corre solo con el boton activo, la Surface viva y un Link en primer plano. */
    private fun syncScreen() {
        screen?.stop()
        screen = null
        val l = link ?: return
        if (!surfaceReady) return
        if (stage.width == 0) return
        // El monitor virtual toma el tamano del area de video, en la orientacion actual.
        android.util.Log.i("spenmouse", "video: pido ${stage.width}x${stage.height - imeH}")
        screen = Screen(pairing!!, l, video.holder.surface, stage.width, (stage.height - imeH).coerceAtLeast(1)) { vw, vh ->
            runOnUiThread {
                this.vw = vw
                this.vh = vh
                fitVideo()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == Intent.ACTION_VIEW) intent.dataString?.let(::pair)
        // `am start --ez workspaces true`: abre el panel sin tocar la pantalla (atajos, pruebas).
        if (intent.getBooleanExtra("workspaces", false)) stage.postDelayed(::askWorkspaces, 1500)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.systemBars())
        }
        if (!wifiLock.isHeld) wifiLock.acquire()
        startLink()
    }

    override fun onPause() {
        resumed = false
        stage.removeCallbacks(resize)
        wsDialog?.dismiss()
        wsDialog = null
        wsPending = false
        mods.forEach { it.isOn = false }
        stopLink()
        if (wifiLock.isHeld) wifiLock.release()
        super.onPause()
    }

    private fun setNotifSync(on: Boolean) {
        val changed = on != notifSync
        notifSync = on
        NotifBridge.enabled = on
        getPreferences(MODE_PRIVATE).edit().putBoolean("notif_sync", on).apply()
        if (on) {
            NotifBridge.ensureChannels(this)
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
            if (changed && !hasNotifListenerAccess(this)) {
                AlertDialog.Builder(this)
                    .setTitle("Notificaciones unificadas")
                    .setMessage("Para enviar las notificaciones del teléfono a la PC, activa el acceso a notificaciones para S Pen Mouse.")
                    .setPositiveButton("Abrir ajustes") { _, _ ->
                        startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    }
                    .setNegativeButton("Solo recibir de la PC", null)
                    .show()
            }
            if (pairing != null) {
                SyncService.send(this, if (resumed) SyncService.ACTION_PAUSE_LINK else SyncService.ACTION_RESUME_LINK)
            }
        } else if (!keepMonitor) {
            SyncService.send(this, SyncService.ACTION_STOP)
        } else if (pairing != null) {
            SyncService.send(this, if (resumed) SyncService.ACTION_PAUSE_LINK else SyncService.ACTION_RESUME_LINK)
        }
    }

    private fun setKeepMonitor(on: Boolean) {
        keepMonitor = on
        NotifBridge.keepMonitor = on
        getPreferences(MODE_PRIVATE).edit().putBoolean("keep_monitor", on).apply()
        link?.sendText(KEEP_VIRTUAL + (if (on) "1;" else "0;"))
        if (on) {
            NotifBridge.ensureChannels(this)
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 102)
            }
            if (pairing != null) {
                SyncService.send(this, if (resumed) SyncService.ACTION_PAUSE_LINK else SyncService.ACTION_RESUME_LINK)
            }
        } else if (!notifSync) {
            SyncService.send(this, SyncService.ACTION_STOP)
        } else if (pairing != null) {
            SyncService.send(this, if (resumed) SyncService.ACTION_PAUSE_LINK else SyncService.ACTION_RESUME_LINK)
        }
    }

    private fun setScreenOff(on: Boolean) {
        if (screenOff == on) return
        screenOff = on
        link?.sendText(SCREEN_OFF + (if (on) "1;" else "0;"))
    }

    private fun startLink() {
        val p = pairing ?: return
        if (NotifBridge.needsBackgroundService) SyncService.send(this, SyncService.ACTION_PAUSE_LINK)
        lateinit var l: Link
        val prefs = getPreferences(MODE_PRIVATE)
        l = Link(
            p,
            onWorkspaces = { list -> runOnUiThread { if (link === l) showWorkspaces(list) } },
            // MACs de la laptop vistas en cada red: con ellas la app la despierta al abrirse.
            macs = { prefs.getStringSet("macs", emptySet()).orEmpty() },
            onClip = { text -> runOnUiThread { if (link === l) setPhoneClipboard(text) } },
            onMac = { mac -> prefs.edit().putStringSet("macs", prefs.getStringSet("macs", emptySet()).orEmpty() + mac).apply() },
            onIme = { open -> runOnUiThread { if (link === l && open && !keyboardToggle.isOn) keyboardToggle.isOn = true } },
            onNotif = { id, app, title, body, icon -> NotifBridge.onPcNotif(this, id, app, title, body, icon) },
            onNotifRemoved = { id -> NotifBridge.onPcNotifRemoved(this, id) },
            onScreenOff = { off ->
                runOnUiThread {
                    if (link === l) {
                        screenOff = off
                        if (screenOffToggle.isOn != off) screenOffToggle.isOn = off
                    }
                }
            },
        ) { connected ->
            if (connected && keepMonitor) l.sendText("${KEEP_VIRTUAL}1;")
            if (connected && screenOff) l.sendText("${SCREEN_OFF}1;")
            runOnUiThread { if (link === l) showStatus(connected) }
        }
        link = l
        NotifBridge.attachForeground(l)
        pad.link = l
        l.start()
        syncScreen()
    }

    private fun stopLink() {
        pad.link = null
        link?.let {
            NotifBridge.detachForeground(it)
            it.stop()
        }
        link = null
        syncScreen()
        showStatus(false)
        if (NotifBridge.needsBackgroundService && pairing != null) SyncService.send(this, SyncService.ACTION_RESUME_LINK)
    }

    private fun showStatus(connected: Boolean) {
        val p = pairing
        statusName.text = p?.name ?: "Sin emparejar"
        statusState.text = when {
            p == null -> "Toca el icono de enlace"
            connected -> "Conectado"
            else -> "Sin conexión"
        }
        val dotColor = if (p == null) C_MUTED else if (connected) C_OK else C_WARN
        val dotBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        statusDot.background = dotBg
        pillDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        hintTitle.text = if (p == null) "Sin emparejar" else "Touchpad"
        hintBody.text =
            if (p == null) "En la laptop ejecuta spenmouse-receiver pair\ny pega aquí la URI con el icono de enlace."
            else "Lápiz o un dedo: mover\nPunta o toque: clic  ·  Dos dedos: scroll\nBotón del lápiz: clic; sostenido, clic derecho\nModo móvil (con Pantalla): tocar directo y más zoom"
    }

    private fun pair(uri: String) {
        val p = try {
            Pairing.parse(uri)
        } catch (e: IllegalArgumentException) {
            AlertDialog.Builder(this)
                .setTitle("URI de emparejamiento inválida")
                .setMessage(e.message)
                .setPositiveButton("Aceptar", null)
                .show()
            return
        }
        getPreferences(MODE_PRIVATE).edit()
            .putString("host", p.host).putInt("port", p.port).putString("key", p.key).putString("name", p.name)
            .putString("alt", p.alt.joinToString(","))
            .putStringSet("macs", getPreferences(MODE_PRIVATE).getStringSet("macs", emptySet()).orEmpty() + p.macs)
            .apply()
        pairing = p
        clearText()
        if (resumed) {
            stopLink()
            startLink()
        } else {
            showStatus(false)
            if (NotifBridge.needsBackgroundService) SyncService.send(this, SyncService.ACTION_RESUME_LINK)
        }
    }

    private fun askUri() {
        val input = EditText(this).apply {
            hint = "spenmouse://pair?host=...&port=...&key=...&name=..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Pegar URI de emparejamiento")
            .setView(input)
            .setPositiveButton("Emparejar") { _, _ -> pair(input.text.toString()) }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
