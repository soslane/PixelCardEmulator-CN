package io.github.realtvop.pixelcardemulator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.util.concurrent.Executors

/**
 * Keeps the active card's UID emulation alive across screen-off periods.
 *
 * The NFC controller forgets the emulated UID after a while (screen off, NFC
 * stack reset, other NFC use), so whenever the screen turns on or the user
 * unlocks the phone we simply re-apply the active card. No polling: the
 * service only wakes on those two broadcasts.
 */
class ScreenOnReactivationService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var lastReactivationAt = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> reactivate()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(
            NotificationId,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        registerReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!shouldRun(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.getBooleanExtra(ExtraReactivateNow, false) == true) {
            reactivate()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun reactivate() {
        // SCREEN_ON and USER_PRESENT usually arrive back to back; one re-apply is enough.
        val now = System.currentTimeMillis()
        if (now - lastReactivationAt < DebounceMillis) return
        lastReactivationAt = now
        executor.execute {
            runCatching {
                val store = CardStore(this)
                if (!store.loadScreenOnReactivation()) return@runCatching
                val activeId = store.loadActiveCardId() ?: return@runCatching
                val card = store.loadCards().find { it.id == activeId } ?: return@runCatching
                NfcEmulationCoordinator(this).activate(card.uid.hexToBytes())
            }
            if (!shouldRun(this)) {
                stopSelf()
            }
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                ChannelId,
                getString(R.string.screen_on_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.screen_on_channel_description)
                setShowBadge(false)
            },
        )
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, ChannelId)
            .setSmallIcon(R.drawable.ic_contactless)
            .setContentTitle(getString(R.string.screen_on_notification_title))
            .setContentText(getString(R.string.screen_on_notification_text))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        private const val ChannelId = "screen_on_reactivation"
        private const val NotificationId = 1001
        private const val DebounceMillis = 2_000L
        private const val ExtraReactivateNow = "reactivate_now"

        /** The service only makes sense while a card is active and the setting is on. */
        fun shouldRun(context: Context): Boolean {
            val store = CardStore(context)
            return store.loadScreenOnReactivation() && store.loadActiveCardId() != null
        }

        /** Start or stop the service to match the current setting and active card. */
        fun sync(context: Context, reactivateNow: Boolean = false) {
            val appContext = context.applicationContext
            if (shouldRun(appContext)) {
                val intent = Intent(appContext, ScreenOnReactivationService::class.java)
                    .putExtra(ExtraReactivateNow, reactivateNow)
                // Starting a foreground service from the background can be refused on
                // Android 12+; the next app launch, tile tap or boot will retry.
                runCatching { appContext.startForegroundService(intent) }
            } else {
                runCatching {
                    appContext.stopService(Intent(appContext, ScreenOnReactivationService::class.java))
                }
            }
        }
    }
}

/** After a reboot, restore the keep-alive service (and re-apply the card once). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ScreenOnReactivationService.sync(context, reactivateNow = true)
        }
    }
}
