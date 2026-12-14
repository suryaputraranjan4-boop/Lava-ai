package com.example.service

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

private const val TAG = "LavaAssistantService"
private const val CHANNEL_ID = "lava_live_channel"
private const val NOTIFICATION_ID = 4109

/**
 * Android 14/15/16 compliant Foreground Service keeping Lava's live microphone
 * listening, barge-in detection, and MediaProjection screen sharing active
 * while switching between applications.
 */
class LavaAssistantService : Service() {

    private lateinit var controller: LavaSessionController
    private var hasActiveProjectionType = false

    override fun onCreate() {
        super.onCreate()
        controller = LavaSessionController.getInstance(applicationContext)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            stopForegroundAndSelf()
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_START_VOICE -> {
                promoteForeground(includeMediaProjection = hasActiveProjectionType)
            }

            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }

                if (resultCode == Activity.RESULT_OK && projectionData != null) {
                    hasActiveProjectionType = true
                    if (promoteForeground(includeMediaProjection = true)) {
                        val ok = controller.attachMediaProjectionFromService(resultCode, projectionData)
                        if (!ok) {
                            hasActiveProjectionType = false
                            if (controller.uiState.value.isSessionActive) {
                                updateNotificationOnly()
                            } else {
                                stopForegroundAndSelf()
                            }
                        }
                    } else {
                        hasActiveProjectionType = false
                    }
                } else {
                    stopForegroundAndSelf()
                }
            }

            ACTION_INTERRUPT -> {
                controller.interruptAssistantNow()
                updateNotificationOnly()
            }

            ACTION_TOGGLE_MUTE -> {
                controller.toggleMute()
                updateNotificationOnly()
            }

            ACTION_REFRESH -> {
                hasActiveProjectionType = controller.uiState.value.isScreenSharing
                if (controller.uiState.value.isSessionActive || hasActiveProjectionType) {
                    promoteForeground(includeMediaProjection = hasActiveProjectionType)
                } else {
                    stopForegroundAndSelf()
                }
            }

            ACTION_STOP -> {
                hasActiveProjectionType = false
                controller.stopSession()
                stopForegroundAndSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        controller.setForegroundServiceRunning(false)
        super.onDestroy()
    }

    private fun promoteForeground(includeMediaProjection: Boolean): Boolean {
        val notification = buildNotification()
        val hasMicPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var mask = 0
            if (hasMicPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (includeMediaProjection) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            mask
        } else {
            0
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && serviceType == 0) {
            Log.w(TAG, "Cannot start foreground service on API 34+ without mic permission or MediaProjection")
            stopForegroundAndSelf()
            return false
        }

        return try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
            controller.setForegroundServiceRunning(true)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed starting foreground service with type=$serviceType", e)
            stopForegroundAndSelf()
            false
        }
    }

    private fun updateNotificationOnly() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Unable to update service notification", e)
        }
    }

    private fun stopForegroundAndSelf() {
        controller.setForegroundServiceRunning(false)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val state = controller.uiState.value
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val interruptPending = serviceActionPendingIntent(ACTION_INTERRUPT, 1)
        val mutePending = serviceActionPendingIntent(ACTION_TOGGLE_MUTE, 2)
        val stopPending = serviceActionPendingIntent(ACTION_STOP, 3)

        val statusLine = buildString {
            append(if (state.isMuted) "Mic muted" else "Listening with barge-in")
            if (state.isScreenSharing) {
                append(" • Screen sharing active")
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lava_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(statusLine)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(0, getString(R.string.action_interrupt), interruptPending)
            .addAction(0, if (state.isMuted) "Unmute" else "Mute", mutePending)
            .addAction(0, "End", stopPending)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun serviceActionPendingIntent(action: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, LavaAssistantService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val ACTION_START_VOICE = "com.example.lava.ACTION_START_VOICE"
        private const val ACTION_START_PROJECTION = "com.example.lava.ACTION_START_PROJECTION"
        private const val ACTION_INTERRUPT = "com.example.lava.ACTION_INTERRUPT"
        private const val ACTION_TOGGLE_MUTE = "com.example.lava.ACTION_TOGGLE_MUTE"
        private const val ACTION_REFRESH = "com.example.lava.ACTION_REFRESH"
        private const val ACTION_STOP = "com.example.lava.ACTION_STOP"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        fun startVoiceForeground(context: Context) {
            val intent = Intent(context, LavaAssistantService::class.java).apply {
                action = ACTION_START_VOICE
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "Foreground service start blocked by OS", e)
            }
        }

        fun promoteForMediaProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, LavaAssistantService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, data)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                Log.e(TAG, "MediaProjection foreground service start blocked by OS", e)
            }
        }

        fun refreshServiceNotification(context: Context) {
            val state = LavaSessionController.getInstance(context).uiState.value
            if (!state.isForegroundServiceRunning) return
            val intent = Intent(context, LavaAssistantService::class.java).apply {
                action = ACTION_REFRESH
            }
            try {
                context.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to refresh service notification while in background", e)
            }
        }

        fun stopService(context: Context) {
            try {
                context.stopService(Intent(context, LavaAssistantService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
