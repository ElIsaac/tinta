package dev.spenmouse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.IBinder
import android.provider.Settings
import android.util.Base64
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.ConcurrentHashMap

const val NOTIF_BEGIN = "\uE02B"
const val NOTIF_END = "\uE02C"
const val NOTIF_CLOSE = "\uE02D"
const val KEEP_VIRTUAL = "\uE02E"

private const val CHANNEL_PC = "pc_notifs"
private const val CHANNEL_SYNC = "sync_service"
private const val PC_NOTIF_ID = 1000
private const val SYNC_NOTIF_ID = 1
private const val PREF_NOTIF_SYNC = "notif_sync"
private const val PREF_KEEP_MONITOR = "keep_monitor"
private const val EXTRA_NOTIF_ID = "notif_id"

private fun stripPrivate(s: String) = s.filter { it !in '\uE000'..'\uF8FF' }

private fun cleanOneLine(s: String, max: Int) =
    stripPrivate(s).replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim().take(max)

/** Codifica una notificacion del telefono para viajar por el flujo cifrado TEXT (U+E02B..U+E02C). */
fun encodePhoneNotif(id: String, app: String, title: String, body: String): String {
    val cid = cleanOneLine(id, 160)
    val capp = cleanOneLine(app, 64)
    val ctitle = cleanOneLine(title, 200)
    val cbody = stripPrivate(body).replace("\r", "").take(1000)
    return "$NOTIF_BEGIN$cid\t$capp\t$ctitle\t$cbody$NOTIF_END"
}

/** Codifica el descarte de una notificacion (U+E02D <id>;). */
fun encodePhoneClose(id: String): String {
    val cid = cleanOneLine(id, 160).replace(";", "")
    return if (cid.isEmpty()) "" else "$NOTIF_CLOSE$cid;"
}

/** Icono de la PC (base64 de una imagen chica); null si no es valido o excede 256x256. */
private fun decodeIcon(b64: String): Bitmap? = try {
    val bytes = Base64.decode(b64, Base64.DEFAULT)
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    if (o.outWidth !in 1..256 || o.outHeight !in 1..256) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
} catch (_: Exception) {
    null
}

fun appPrefs(context: Context) = context.getSharedPreferences("MainActivity", Context.MODE_PRIVATE)

fun loadPairing(context: Context): Pairing? {
    val p = appPrefs(context)
    val key = p.getString("key", null) ?: return null
    val host = p.getString("host", "") ?: return null
    if (host.isEmpty()) return null
    return Pairing(
        host,
        p.getInt("port", DEFAULT_PORT),
        key,
        p.getString("name", "") ?: host,
        p.getString("alt", "")?.split(',')?.filter { it.isNotEmpty() }.orEmpty(),
    )
}

fun hasNotifListenerAccess(context: Context): Boolean {
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
    val me = ComponentName(context, NotifListener::class.java).flattenToString()
    val shortMe = ComponentName(context, NotifListener::class.java).flattenToShortString()
    return enabled.split(':').any { it == me || it == shortMe }
}

/** Puente unico entre las notificaciones de Android y el Link activo (primer o segundo plano). */
object NotifBridge {
    @Volatile var enabled = false
    @Volatile var keepMonitor = false
    @Volatile var lastPadW = 1500
    @Volatile var lastPadH = 700
    @Volatile var onKeepMonitorChanged: ((Boolean) -> Unit)? = null
    @Volatile private var foregroundLink: Link? = null
    @Volatile private var backgroundLink: Link? = null
    @Volatile internal var listener: NotifListener? = null
    private val recentSent = LinkedHashMap<String, String>()

    val needsBackgroundService: Boolean get() = enabled || keepMonitor

    fun activeLink(): Link? = foregroundLink ?: backgroundLink

    fun attachForeground(link: Link) {
        foregroundLink = link
    }

    fun detachForeground(link: Link) {
        if (link.padW > 0 && link.padH > 0) {
            lastPadW = link.padW
            lastPadH = link.padH
        }
        if (foregroundLink === link) foregroundLink = null
    }

    fun attachBackground(link: Link) {
        backgroundLink = link
    }

    fun detachBackground(link: Link) {
        if (backgroundLink === link) backgroundLink = null
    }

    fun isForegroundActive(): Boolean = foregroundLink != null

    fun onPhonePosted(key: String, app: String, title: String, body: String) {
        if (!enabled) return
        val link = activeLink() ?: return
        if (!link.isConnected) return
        val sig = "$app\u0000$title\u0000$body"
        synchronized(recentSent) {
            if (recentSent[key] == sig) return
            if (recentSent.size >= 64) {
                val first = recentSent.keys.firstOrNull()
                if (first != null) recentSent.remove(first)
            }
            recentSent[key] = sig
        }
        link.sendText(encodePhoneNotif(key, app, title, body))
    }

    fun onPhoneRemoved(key: String) {
        synchronized(recentSent) { recentSent.remove(key) }
        if (!enabled) return
        val link = activeLink() ?: return
        if (!link.isConnected) return
        val msg = encodePhoneClose(key)
        if (msg.isNotEmpty()) link.sendText(msg)
    }

    fun onLocalPcNotifDismissed(id: String) {
        if (!enabled) return
        val link = activeLink() ?: return
        if (!link.isConnected) return
        val msg = encodePhoneClose(id)
        if (msg.isNotEmpty()) link.sendText(msg)
    }

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_PC) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_PC, "Notificaciones de la PC", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        if (nm.getNotificationChannel(CHANNEL_SYNC) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_SYNC, "Sincronización en segundo plano", NotificationManager.IMPORTANCE_MIN)
            )
        }
    }

    fun onPcNotif(context: Context, id: String, app: String, title: String, body: String, icon: String?) {
        if (!enabled) return
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context, id.hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissIntent = Intent(context, NotifDismissReceiver::class.java).apply {
            putExtra(EXTRA_NOTIF_ID, id)
        }
        val deletePi = PendingIntent.getBroadcast(
            context, id.hashCode(), dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val header = title.ifBlank { app.ifBlank { "PC" } }
        val builder = Notification.Builder(context, CHANNEL_PC)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(header)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)
        if (app.isNotBlank()) builder.setSubText(app)
        icon?.let(::decodeIcon)?.let { builder.setLargeIcon(it) }
        if (body.isNotBlank()) builder.setStyle(Notification.BigTextStyle().bigText(body))
        try {
            context.getSystemService(NotificationManager::class.java).notify(id, PC_NOTIF_ID, builder.build())
        } catch (_: SecurityException) {
            // sin permiso POST_NOTIFICATIONS
        }
    }

    fun onPcNotifRemoved(context: Context, id: String) {
        if (!enabled) return
        context.getSystemService(NotificationManager::class.java).cancel(id, PC_NOTIF_ID)
        if (!id.startsWith("pc:")) {
            synchronized(recentSent) { recentSent.remove(id) }
            try {
                listener?.cancelNotification(id)
            } catch (_: SecurityException) {
            }
        }
    }
}

/** Escucha notificaciones de otras apps en Android para reenviarlas a la PC. */
class NotifListener : NotificationListenerService() {
    private val appLabels = ConcurrentHashMap<String, String>()

    override fun onListenerConnected() {
        NotifBridge.listener = this
        NotifBridge.enabled = appPrefs(this).getBoolean(PREF_NOTIF_SYNC, false)
    }

    override fun onListenerDisconnected() {
        if (NotifBridge.listener === this) NotifBridge.listener = null
    }

    private fun appName(pkg: String): String = appLabels.getOrPut(pkg) {
        try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (sbn.isOngoing) return
        if ((n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY)) != 0) return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val body = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT))?.toString().orEmpty()
        if (title.isBlank() && body.isBlank()) return
        NotifBridge.onPhonePosted(sbn.key, appName(sbn.packageName), title, body)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        NotifBridge.onPhoneRemoved(sbn.key)
    }
}

/** Reenvia a la PC el descarte cuando el usuario desliza una notificacion reflejada en Android. */
class NotifDismissReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_NOTIF_ID) ?: return
        NotifBridge.onLocalPcNotifDismissed(id)
    }
}

/** Servicio ligero en primer plano para mantener la sincronizacion cuando la app pasa a segundo plano. */
class SyncService : Service() {
    private var bgLink: Link? = null
    private var pcName = "PC"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = appPrefs(this)
        when (intent?.action) {
            ACTION_RELEASE_MONITOR -> {
                prefs.edit().putBoolean(PREF_KEEP_MONITOR, false).apply()
                NotifBridge.keepMonitor = false
                NotifBridge.onKeepMonitorChanged?.invoke(false)
                NotifBridge.activeLink()?.sendText("${KEEP_VIRTUAL}0;")
                if (!NotifBridge.enabled) {
                    stopBgLink()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                enterForeground(connected = NotifBridge.activeLink()?.isConnected == true)
                return START_STICKY
            }
            ACTION_STOP -> {
                stopBgLink()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_LINK -> {
                NotifBridge.enabled = prefs.getBoolean(PREF_NOTIF_SYNC, false)
                NotifBridge.keepMonitor = prefs.getBoolean(PREF_KEEP_MONITOR, false)
                pcName = loadPairing(this)?.name ?: "PC"
                if (!NotifBridge.needsBackgroundService) {
                    stopBgLink()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                enterForeground(connected = true)
                stopBgLink()
                return START_STICKY
            }
            ACTION_RESUME_LINK, ACTION_START, null -> {
                NotifBridge.enabled = prefs.getBoolean(PREF_NOTIF_SYNC, false)
                NotifBridge.keepMonitor = prefs.getBoolean(PREF_KEEP_MONITOR, false)
                val p = loadPairing(this)
                if (!NotifBridge.needsBackgroundService || p == null) {
                    stopBgLink()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                pcName = p.name
                enterForeground(connected = false)
                if (!NotifBridge.isForegroundActive() && bgLink == null) {
                    startBgLink(p)
                }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopBgLink()
        super.onDestroy()
    }

    private fun enterForeground(connected: Boolean) {
        NotifBridge.ensureChannels(this)
        startForeground(SYNC_NOTIF_ID, buildStatusNotif(connected), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
    }

    private fun buildStatusNotif(connected: Boolean): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = when {
            NotifBridge.keepMonitor && NotifBridge.enabled -> "Monitor y notificaciones activos"
            NotifBridge.keepMonitor -> "Monitor virtual activo"
            else -> "Notificaciones sincronizadas"
        }
        val text = when {
            !connected -> "Esperando a $pcName"
            NotifBridge.keepMonitor -> "Conectado a $pcName · sin consumo de video"
            else -> "Conectado a $pcName"
        }
        val builder = Notification.Builder(this, CHANNEL_SYNC)
            .setSmallIcon(if (NotifBridge.keepMonitor) R.drawable.ic_pin else R.drawable.ic_bell)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(pi)
        if (NotifBridge.keepMonitor) {
            val releasePi = PendingIntent.getService(
                this, 2,
                Intent(this, SyncService::class.java).setAction(ACTION_RELEASE_MONITOR),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "Soltar monitor", releasePi).build())
        }
        return builder.build()
    }

    private fun startBgLink(p: Pairing) {
        val prefs = appPrefs(this)
        lateinit var l: Link
        l = Link(
            p,
            macs = { prefs.getStringSet("macs", emptySet()).orEmpty() },
            onNotif = { id, app, title, body, icon -> NotifBridge.onPcNotif(this, id, app, title, body, icon) },
            onNotifRemoved = { id -> NotifBridge.onPcNotifRemoved(this, id) },
        ) { connected ->
            if (connected && NotifBridge.keepMonitor) l.sendText("${KEEP_VIRTUAL}1;")
            try {
                getSystemService(NotificationManager::class.java).notify(SYNC_NOTIF_ID, buildStatusNotif(connected))
            } catch (_: SecurityException) {
            }
        }
        l.padW = NotifBridge.lastPadW
        l.padH = NotifBridge.lastPadH
        bgLink = l
        NotifBridge.attachBackground(l)
        l.start()
    }

    private fun stopBgLink() {
        bgLink?.let {
            NotifBridge.detachBackground(it)
            it.stop()
        }
        bgLink = null
    }

    companion object {
        const val ACTION_START = "dev.spenmouse.SYNC_START"
        const val ACTION_PAUSE_LINK = "dev.spenmouse.SYNC_PAUSE"
        const val ACTION_RESUME_LINK = "dev.spenmouse.SYNC_RESUME"
        const val ACTION_RELEASE_MONITOR = "dev.spenmouse.RELEASE_MONITOR"
        const val ACTION_STOP = "dev.spenmouse.SYNC_STOP"

        fun send(context: Context, action: String) {
            val intent = Intent(context, SyncService::class.java).setAction(action)
            try {
                if (action == ACTION_STOP) context.startService(intent)
                else context.startForegroundService(intent)
            } catch (_: Exception) {
            }
        }
    }
}
