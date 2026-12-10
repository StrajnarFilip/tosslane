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
    @Suppress("DEPRECATION")
    override fun onClick() {
        if (SDK_INT >= 34) startActivityAndCollapse(openLane())
        else startActivityAndCollapse(Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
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
                val pi = PendingIntent.getService(this,0,Intent(this,ActiveTransfer::class.java).setAction(label),PendingIntent.FLAG_IMMUTABLE)
                b.addAction(Notification.Action.Builder(null,label,pi).build())
            }
            if (s.phase == Phase.TRANSFERRING) {
                b.setProgress(100,(s.done * 100 / s.total.coerceAtLeast(1)).toInt(),false)
                control("Pause")
            }
            if (s.phase == Phase.PAUSED) control("Resume")
            if (s.active || s.phase == Phase.PAUSED) control("Cancel")
            return b.build()
        }
        startForeground(12, notification(engine.status.value))
        updates = engine.scope.launch {
            engine.status.collect { s -> manager.notify(12, notification(s)); delay(350) }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "Pause" -> engine.pause()
            "Resume" -> engine.resume(engine.status.value.id)
            "Cancel" -> engine.cancel()
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { updates?.cancel(); super.onDestroy() }
}
