// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.air

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.annotation.StringRes
import com.droidance.core.device.presentation.LocalizedNotifications
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.droidance.core.device.R
import com.droidance.core.agent.debug.DebugLogAppender
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.util.UUID

enum class AirPairingNotificationAvailability {
    AVAILABLE,
    PERMISSION_REQUIRED,
    APP_NOTIFICATIONS_DISABLED,
    CHANNEL_DISABLED,
    POST_FAILED
}

data class PairingNotificationPostResult(
    val posted: Boolean,
    val availability: AirPairingNotificationAvailability,
    val detail: String = ""
)

@Singleton
class AirModeNotificationController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val debugLogAppender: DebugLogAppender
) {
    companion object {
        const val CHANNEL_ID = "droidance_air_pairing"
        const val NOTIFICATION_ID = 9821
        const val ACTION_SUBMIT_CODE = "com.droidance.air.SUBMIT_PAIRING_CODE"
        const val KEY_PAIRING_CODE = "pairing_code"
        private const val KEY_PAIRING_SESSION = "com.droidance.air.pairing_session"
        private const val KEY_PAIRING_BOOT = "com.droidance.air.pairing_boot"
    }

    @Volatile private var pairingNotificationActive = false
    @Volatile private var inputSession: String? = null
    @Volatile private var mayRestoreInputSession = true

    private val notificationManager = NotificationManagerCompat.from(context)
    private val localizedContext get() = ContextCompat.getContextForLanguage(context)

    private fun ensureChannel() {
        val channel = NotificationChannelCompat.Builder(
            CHANNEL_ID,
            NotificationManager.IMPORTANCE_HIGH
        ).setName(localizedContext.getString(R.string.settings_air_notification_channel)).build()
        notificationManager.createNotificationChannel(channel)
    }

    fun refreshLanguage() {
        if (notificationManager.getNotificationChannel(CHANNEL_ID) != null) ensureChannel()
        LocalizedNotifications.refresh(context, setOf(NOTIFICATION_ID, NOTIFICATION_ID + 1)) { builder, notification ->
            if (notification.actions?.isNotEmpty() == true) {
                val session = notification.extras.getString(KEY_PAIRING_SESSION)
                builder.clearActions()
                if (session != null) {
                    builder.addAction(pairingCodeAction(session))
                }
            }
        }
    }

    // System UI may remove RemoteInput actions before the submitted broadcast reaches us.
    fun currentPairingSession(): String? = inputSession ?: if (mayRestoreInputSession) restoredInputSession() else null

    private fun clearInputSession() {
        mayRestoreInputSession = false
        inputSession = null
    }

    private fun restoredInputSession(): String? = runCatching {
        val notification = notificationManager.activeNotifications
            .firstOrNull { it.id == NOTIFICATION_ID && it.tag == null }?.notification
            ?: return@runCatching null
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        if (boot < 0 || notification.extras.getInt(KEY_PAIRING_BOOT, -2) != boot ||
            notification.actions.isNullOrEmpty()) return@runCatching null
        notification.extras.getString(KEY_PAIRING_SESSION)
    }.getOrNull()

    fun availability(): AirPairingNotificationAvailability {
        if (runCatching { ensureChannel() }.isFailure) {
            return AirPairingNotificationAvailability.POST_FAILED
        }
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return AirPairingNotificationAvailability.PERMISSION_REQUIRED
        }
        if (!notificationManager.areNotificationsEnabled()) {
            return AirPairingNotificationAvailability.APP_NOTIFICATIONS_DISABLED
        }
        val channel = context.getSystemService(NotificationManager::class.java)
            .getNotificationChannel(CHANNEL_ID)
        if (channel == null) {
            return AirPairingNotificationAvailability.POST_FAILED
        }
        if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return AirPairingNotificationAvailability.CHANNEL_DISABLED
        }
        return AirPairingNotificationAvailability.AVAILABLE
    }

    private fun builder(@StringRes title: Int, @StringRes text: Int): NotificationCompat.Builder =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .apply { LocalizedNotifications.setText(this, context, title, text) }
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOnlyAlertOnce(true)

    private fun showStatus(@StringRes title: Int, @StringRes text: Int, ongoing: Boolean, indeterminate: Boolean = false, timeoutMs: Long = 0L) {
        ensureChannel()
        val notification = builder(title, text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setProgress(0, 0, indeterminate)
            .setTimeoutAfter(timeoutMs)
            .build()
        post("status", notification)
    }

    fun showPairingRequest(
        failure: AirPairingFailure? = null,
        alert: Boolean = true
    ): PairingNotificationPostResult {
        val availability = availability()
        if (availability != AirPairingNotificationAvailability.AVAILABLE) {
            logPairingEvent(
                "AIR pairing notification blocked: availability=${availability.name.lowercase()}"
            )
            return PairingNotificationPostResult(false, availability)
        }
        pairingNotificationActive = true
        val session = currentPairingSession() ?: UUID.randomUUID().toString()
        val text = failure?.messageRes() ?: R.string.settings_air_notification_text
        val title = if (failure == null) R.string.settings_air_notification_title
            else R.string.settings_air_notification_failed_title
        val notification = builder(title, text)
            .setSilent(!alert)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(false)
            .setOngoing(true)
            .setPriority(if (alert) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .addExtras(android.os.Bundle().apply {
                putString(KEY_PAIRING_SESSION, session)
                putInt(KEY_PAIRING_BOOT, Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1))
            })
            .addAction(pairingCodeAction(session))
            .build()

        // Updating in place preserves a reply box the user has already opened.
        return post(if (alert) "pairing_request" else "pairing_input_ready", notification).fold(
            onSuccess = {
                inputSession = session
                mayRestoreInputSession = false
                PairingNotificationPostResult(
                    posted = true,
                    availability = AirPairingNotificationAvailability.AVAILABLE
                )
            },
            onFailure = { error ->
                PairingNotificationPostResult(
                    posted = false,
                    availability = AirPairingNotificationAvailability.POST_FAILED,
                    detail = error.message.orEmpty().take(160)
                )
            }
        )
    }

    private fun pairingCodeAction(session: String): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel(localizedContext.getString(R.string.settings_air_notification_input_label))
            .build()
        val submitIntent = Intent(context, AirModePairingReceiver::class.java).apply {
            action = ACTION_SUBMIT_CODE
            data = Uri.parse("droidance://air-pairing/$session")
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 0, submitIntent,
            // RemoteInput needs a mutable intent; the flag exists, and is required, from Android 12.
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        )
        return NotificationCompat.Action.Builder(
            0, localizedContext.getString(R.string.settings_air_notification_action), pendingIntent
        ).addRemoteInput(remoteInput).build()
    }

    private fun post(kind: String, notification: android.app.Notification): Result<Unit> =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Notification permission unavailable")
            }
            notificationManager.notify(NOTIFICATION_ID, notification)
        }
            .onSuccess {
                logPairingEvent(
                    "AIR pairing notification sent: kind=$kind notifications_enabled=${notificationManager.areNotificationsEnabled()}"
                )
            }
            .onFailure { error ->
                logPairingEvent(
                    "AIR pairing notification failed: kind=$kind ${error::class.java.simpleName}: " +
                        error.message.orEmpty().take(160)
                )
            }

    private fun logPairingEvent(event: String) {
        debugLogAppender.appendEvent(event)
        debugLogAppender.appendPersistentEvent("air-pairing", event)
    }

    fun showPairingSubmitted() {
        clearInputSession()
        pairingNotificationActive = true
        showStatus(
            R.string.settings_air_notification_submitted_title,
            R.string.settings_air_notification_submitted_text,
            ongoing = false,
            indeterminate = true
        )
    }

    fun showPairingWaitingForService() {
        clearInputSession()
        pairingNotificationActive = true
        showStatus(
            R.string.settings_air_notification_submitted_title,
            R.string.settings_air_notification_waiting_text,
            ongoing = false,
            indeterminate = true
        )
    }

    fun showPairingConnecting() {
        if (!pairingNotificationActive) return
        showStatus(
            R.string.settings_air_notification_succeeded_title, R.string.settings_air_notification_connecting_text,
            ongoing = false, indeterminate = true
        )
    }

    fun showPairingSucceeded() {
        if (!pairingNotificationActive) return
        clearInputSession()
        pairingNotificationActive = false
        showStatus(
            R.string.settings_air_notification_succeeded_title,
            R.string.settings_air_notification_succeeded_text,
            ongoing = false,
            indeterminate = false
        )
    }

    fun showConnectionFailure(failure: AirPairingFailure) {
        if (!pairingNotificationActive) return
        clearInputSession()
        pairingNotificationActive = false
        showStatus(
            R.string.settings_air_notification_connection_failed_title,
            failure.messageRes(),
            ongoing = false
        )
    }

    fun showPairingRequired() {
        clearInputSession()
        pairingNotificationActive = false
        ensureChannel()
        val settingsIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val contentIntent = PendingIntent.getActivity(
            context,
            1,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = builder(
            R.string.settings_air_notification_pairing_required_title,
            R.string.settings_air_notification_pairing_required_text
        )
            .setOnlyAlertOnce(false)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        post("pairing_required", notification)
    }

    fun showRuntimeChannelLost(method: com.droidance.core.device.agent.device.DeviceConnectionMethod) {
        ensureChannel()
        val intent = (context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: Intent().setClassName(context.packageName, "com.droidance.MainActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val notification = builder(
            when (method) {
                com.droidance.core.device.agent.device.DeviceConnectionMethod.ROOT -> R.string.runtime_root_channel_lost_title
                com.droidance.core.device.agent.device.DeviceConnectionMethod.SHIZUKU -> R.string.runtime_shizuku_channel_lost_title
                com.droidance.core.device.agent.device.DeviceConnectionMethod.WIRELESS -> R.string.runtime_air_channel_lost_title
                com.droidance.core.device.agent.device.DeviceConnectionMethod.NETWORK -> R.string.runtime_network_channel_lost_title
            },
            when (method) {
                com.droidance.core.device.agent.device.DeviceConnectionMethod.ROOT -> R.string.runtime_root_channel_lost_text
                com.droidance.core.device.agent.device.DeviceConnectionMethod.SHIZUKU -> R.string.runtime_shizuku_channel_lost_text
                com.droidance.core.device.agent.device.DeviceConnectionMethod.WIRELESS -> R.string.runtime_air_channel_lost_text
                com.droidance.core.device.agent.device.DeviceConnectionMethod.NETWORK -> R.string.runtime_network_channel_lost_text
            }
        ).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(
                context, 2, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )).build()
        runCatching { notificationManager.notify(NOTIFICATION_ID + 1, notification) }
    }

    fun cancelRuntimeChannelLost() {
        notificationManager.cancel(NOTIFICATION_ID + 1)
    }

    fun cancel() {
        clearInputSession()
        pairingNotificationActive = false
        notificationManager.cancel(NOTIFICATION_ID)
        logPairingEvent("AIR pairing notification canceled: id=$NOTIFICATION_ID")
    }
}
