package lane

import android.app.*
import android.content.*
import android.os.Build.VERSION.SDK_INT
import android.service.quicksettings.TileService
import app.tosslane.R
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private fun Context.openLane() = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)

class Tile : TileService() {
    // The PendingIntent overload first exists on API 34. Android 8–13 require Intent.
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    override fun onClick() {
        if (SDK_INT >= 34) startActivityAndCollapse(openLane())
        else startActivityAndCollapse(Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

// A paused job must not keep the connected-device service alive. Its notification
// targets a private activity so external share intents cannot invoke job controls.
class PausedControl : Activity() {
    override fun onCreate(state: android.os.Bundle?) {
        super.onCreate(state)
        val e = (application as PhoneApp).phone.engine
        val id = intent.getStringExtra("job")
        startActivity(Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        if (id != null && e.pending.value.any { it.id == id } && !e.status.value.active) {
            when (intent.action) {
                "Resume" -> e.resume(id)
                "Cancel" -> e.cancel(id)
            }
        }
        finish()
    }
}

fun PhoneApp.pausedNotification(id: String?) {
    val manager = getSystemService(NotificationManager::class.java)
    if (id == null) { manager.cancel(13); return }
    if (!manager.areNotificationsEnabled()) return
    manager.createNotificationChannel(NotificationChannel("active","Transfers",NotificationManager.IMPORTANCE_LOW))
    val builder = Notification.Builder(this,"active").setSmallIcon(R.drawable.plane)
        .setContentTitle("TossLane").setContentText("Transfer paused").setContentIntent(openLane())
    for (label in listOf("Resume","Cancel")) {
        val action = Intent(this,PausedControl::class.java).setAction(label).putExtra("job",id)
        val pi = PendingIntent.getActivity(this,id.hashCode(),action,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        builder.addAction(Notification.Action.Builder(null,label,pi).build())
    }
    manager.notify(13,builder.build())
}

class ActiveTransfer : Service() {
    private val engine get() = (application as PhoneApp).phone.engine
    private var updates: Job? = null
    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("active","Transfers",NotificationManager.IMPORTANCE_LOW))
        fun notification(s: Status): Notification {
            val b = Notification.Builder(this, "active").setSmallIcon(R.drawable.plane)
                .setContentTitle("TossLane").setOngoing(true).setContentIntent(openLane())
                .setContentText(if (s.active) s.message else "Available nearby").setOnlyAlertOnce(true)
            fun control(label: String) {
                val action = Intent(this,ActiveTransfer::class.java).setAction(label).putExtra("job",s.id)
                val pi = PendingIntent.getService(this,s.id.hashCode(),action,PendingIntent.FLAG_IMMUTABLE)
                b.addAction(Notification.Action.Builder(null,label,pi).build())
            }
            if (s.phase == Phase.TRANSFERRING) {
                b.setProgress(100,(s.done * 100 / s.total.coerceAtLeast(1)).toInt(),false)
                if (s.id.isNotEmpty()) control("Pause")
            }
            if (s.active) control("Cancel")
            return b.build()
        }
        startForeground(12, notification(engine.status.value))
        updates = engine.scope.launch {
            engine.status.collect { s -> manager.notify(12, notification(s)); delay(350) }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getStringExtra("job") == engine.status.value.id && engine.status.value.active) when (intent.action) {
            "Pause" -> engine.pause()
            "Cancel" -> engine.cancel()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { updates?.cancel(); super.onDestroy() }
}
