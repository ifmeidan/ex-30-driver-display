package com.ex30companion

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import java.util.concurrent.FutureTask

/**
 * Experimental, opt-in listener for ongoing Google Maps navigation guidance
 * notifications on the head unit (`com.google.android.apps.maps`).
 *
 * Privacy & safety invariants:
 * - Inert unless both system notification access AND the in-app opt-in toggle
 *   ([BridgeSettings.navEnabled]) are enabled.
 * - Pre-filters by exact package name, non-group-summary, and active guidance
 *   flags/category before reading any notification content.
 * - Serializes callbacks and refreshes so an in-flight refresh can never
 *   overwrite a newer callback or resurrect a removed cue.
 */
class NavNotificationListenerService : NotificationListenerService() {

    // Resource loading, local content-provider reads, view inflation and PNG encoding all run
    // in listener order on this worker. A disconnected session can never publish its result.
    private class CaptureSession {
        val thread = HandlerThread("Maps notification capture").apply { start() }
        val worker = Handler(thread.looper)
    }

    @Volatile private var session: CaptureSession? = null
    private val sessionLock = Any()

    override fun onListenerConnected() {
        super.onListenerConnected()
        disconnect()
        val token = CaptureSession()
        synchronized(sessionLock) { session = token }
        NavStateRepository.setRevalidator {
            if (Looper.myLooper() == token.thread.looper) {
                refreshFromActive(token)
            } else {
                val refresh = FutureTask<Unit> { if (session === token) refreshFromActive(token) }
                // A bridge renewal/reconnect waits for fresh data. A UI opt-in can return immediately.
                if (token.worker.post(refresh) && Looper.myLooper() != Looper.getMainLooper()) refresh.get()
            }
        }
        token.worker.post { if (session === token) refreshFromActive(token) }
    }

    override fun onListenerDisconnected() {
        disconnect()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    private fun disconnect() {
        synchronized(sessionLock) {
            val old = session ?: return
            session = null
            NavStateRepository.setRevalidator(null)
            NavStateRepository.clear()
            NavNotificationSelector.reset()
            // Drain already-scheduled revalidators so a waiting bridge thread is released.
            old.thread.quitSafely()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != NavNotificationSelector.GOOGLE_MAPS_PACKAGE) return
        val token = session ?: return
        token.worker.post {
            if (!canCapture(token)) return@post
            if (isEligibleGoogleMapsGuidance(sbn)) {
                val accepted = synchronized(sessionLock) { session === token && NavNotificationSelector.shouldAcceptPost(sbn.key) }
                if (accepted) publish(token, sbn)
            } else if (sbn.key == NavNotificationSelector.currentTrackedKey()) {
                if (isMapsNavigationPost(sbn.packageName, sbn.notification.flags, sbn.notification.category)) {
                    publish(token, sbn, finalUpdate = true)
                } else {
                    refreshFromActive(token)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != NavNotificationSelector.GOOGLE_MAPS_PACKAGE) return
        val token = session ?: return
        token.worker.post {
            if (!canCapture(token)) return@post
            val removedOwner = synchronized(sessionLock) {
                if (session !== token) return@post
                NavNotificationSelector.remove(sbn.key)
            }
            refreshFromActive(token, removedKey = sbn.key, trackedKeyRemoved = removedOwner)
        }
    }

    private fun canCapture(token: CaptureSession): Boolean = synchronized(sessionLock) {
        if (session !== token) return false
        if (BridgeSettings.navEnabled(this) && isPermissionGranted(this)) return true
        NavNotificationSelector.reset()
        NavStateRepository.clear()
        false
    }

    private fun refreshFromActive(token: CaptureSession, removedKey: String? = null, trackedKeyRemoved: Boolean = false) {
        if (!canCapture(token)) return
        val seqBefore = NavStateRepository.currentSeq()
        val active = try {
            activeNotifications
        } catch (_: Throwable) {
            null
        }
        if (active == null) {
            synchronized(sessionLock) {
                if (session !== token) return
                NavNotificationSelector.reset()
                NavStateRepository.clear()
            }
            return
        }

        // Ignore a removed notification even if the binder snapshot still contains it.
        val mapsGuidance = active.filter { sbn ->
            sbn.key != removedKey &&
                isMapsNavigationPost(sbn.packageName, sbn.notification.flags, sbn.notification.category)
        }
        val (ongoing, finalUpdates) = mapsGuidance.partition(::isEligibleGoogleMapsGuidance)
        // Select from keys first. Only inspect the visible content of the chosen notification.
        val byKey = mapsGuidance.associateBy { it.key }
        val selectedKey = synchronized(sessionLock) {
            if (session !== token) return
            NavNotificationSelector.selectActive(
                ongoing.sortedBy { it.postTime }.map { it.key },
                finalUpdates.mapTo(mutableSetOf()) { it.key },
            )
        }
        val selected = byKey[selectedKey]
        val finalUpdate = selected != null && !isEligibleGoogleMapsGuidance(selected)
        val presentation = selected?.let { MapsNotificationPresentation.capture(this, it.notification) }
        val state = NavState(presentationJson = presentation, finalUpdate = finalUpdate)
        synchronized(sessionLock) {
            if (!canCapture(token)) return
            NavStateRepository.applyRefreshIfUnchanged(seqBefore, state, trackedKeyRemoved)
        }
    }

    private fun publish(token: CaptureSession, sbn: StatusBarNotification, finalUpdate: Boolean = false) {
        val presentation = MapsNotificationPresentation.capture(this, sbn.notification)
        synchronized(sessionLock) {
            if (!canCapture(token)) return
            NavStateRepository.update(NavState(presentationJson = presentation, finalUpdate = finalUpdate))
        }
    }

    companion object {
        /**
         * Pure source & metadata filter checked BEFORE reading notification text.
         * Accepts only active ongoing navigation guidance notifications from
         * Google Maps (`com.google.android.apps.maps`), rejecting group summaries,
         * non-ongoing notifications, and generic progress/service notifications.
         */
        fun isEligibleGoogleMapsGuidance(
            packageName: String?,
            flags: Int,
            category: String?,
            isOngoing: Boolean,
        ): Boolean {
            val ongoingFlag = isOngoing || (flags and Notification.FLAG_ONGOING_EVENT) != 0
            return ongoingFlag && isMapsNavigationPost(packageName, flags, category)
        }

        private fun isMapsNavigationPost(packageName: String?, flags: Int, category: String?): Boolean =
            packageName == NavNotificationSelector.GOOGLE_MAPS_PACKAGE &&
                (flags and Notification.FLAG_GROUP_SUMMARY) == 0 &&
                category == Notification.CATEGORY_NAVIGATION

        fun isEligibleGoogleMapsGuidance(sbn: StatusBarNotification): Boolean {
            val n = sbn.notification ?: return false
            return isEligibleGoogleMapsGuidance(
                packageName = sbn.packageName,
                flags = n.flags,
                category = n.category,
                isOngoing = sbn.isOngoing,
            )
        }

        fun isPermissionGranted(context: Context): Boolean =
            context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

        fun ensureRebind(context: Context) {
            if (!BridgeSettings.navEnabled(context) || !isPermissionGranted(context)) return
            try {
                requestRebind(ComponentName(context, NavNotificationListenerService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
