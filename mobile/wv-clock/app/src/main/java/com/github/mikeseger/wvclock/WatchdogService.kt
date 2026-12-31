package com.github.mikeseger.wvclock

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.net.HttpURLConnection
import java.net.URL

/**
 * Runs in the :watchdog process (separate PID from MainActivity).
 *
 * Always runs a liveness probe every LIVENESS_CHECK_INTERVAL_MS against
 * ClockServer on 127.0.0.1. If the main process disappears (e.g. killed by a
 * Google WebView provider update, LMK, or an OEM cleanup) two probes in a row
 * fail and the service relaunches MainActivity.
 *
 * On PowerVR GPU devices it additionally performs the periodic CBUF reset
 * every RESTART_INTERVAL_MS:
 *  1. Adds a 1×1 transparent TYPE_APPLICATION_OVERLAY window via WindowManager.
 *     This makes the :watchdog UID "visible" to Android's BAL enforcement,
 *     granting an unconditional startActivity() exemption — including on
 *     Samsung One UI which blocks every other BAL path.
 *  2. Broadcasts ACTION_KILL_FOR_RESTART — the main process kills itself via
 *     Process.killProcess(), resetting the PowerVR CBUF kernel counter (which
 *     is tracked per-OS-PID by the PowerVR driver).
 *  3. After LAUNCH_DELAY_MS, calls startActivity(MainActivity) while the
 *     overlay window is still visible.
 *  4. Removes the overlay 2 s later.
 *
 * Requires SYSTEM_ALERT_WINDOW ("Appear on top") permission — granted once
 * by the user via Settings. Started on all devices; CBUF restarts run only
 * when PowerVR is detected.
 *
 * Returns START_STICKY so Android re-creates this service if ever killed.
 */
class WatchdogService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    private val restartRunnable = Runnable {
        if (isPowerVr) {
            Log.w(TAG, "WatchdogService: triggering PowerVR CBUF reset (process kill + relaunch)")
            triggerRelaunch("powervr_cbuf")
        }
    }

    private val livenessRunnable = Runnable { checkLiveness() }

    private var isPowerVr = false
    private var relaunchInProgress = false
    private var livenessFailures = 0

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        isPowerVr = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(PREF_IS_POWERVR, false)
        Log.w(TAG, "WatchdogService created in :watchdog process (pid=${android.os.Process.myPid()}, powerVr=$isPowerVr)")
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val requestedPowerVr = intent?.getBooleanExtra(EXTRA_IS_POWERVR, prefs.getBoolean(PREF_IS_POWERVR, false))
            ?: prefs.getBoolean(PREF_IS_POWERVR, false)
        if (requestedPowerVr != isPowerVr || intent?.hasExtra(EXTRA_IS_POWERVR) == true) {
            isPowerVr = requestedPowerVr
            prefs.edit().putBoolean(PREF_IS_POWERVR, isPowerVr).apply()
        }

        // Reset the timers every time MainActivity starts us — gives a fresh
        // window after each process restart.
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(livenessRunnable)
        livenessFailures = 0
        scheduleLivenessCheck()
        if (isPowerVr) {
            handler.postDelayed(restartRunnable, RESTART_INTERVAL_MS)
            Log.w(TAG, "WatchdogService: CBUF restart scheduled in ${RESTART_INTERVAL_MS / 60_000} min; liveness probe every ${LIVENESS_CHECK_INTERVAL_MS / 1000} s")
        } else {
            Log.w(TAG, "WatchdogService: liveness watchdog active (probe every ${LIVENESS_CHECK_INTERVAL_MS / 1000} s)")
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(livenessRunnable)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ logic

    private fun scheduleLivenessCheck() {
        handler.removeCallbacks(livenessRunnable)
        handler.postDelayed(livenessRunnable, LIVENESS_CHECK_INTERVAL_MS)
    }

    private fun checkLiveness() {
        if (relaunchInProgress) {
            scheduleLivenessCheck()
            return
        }
        Thread({
            val alive = isMainServerReachable()
            handler.post {
                if (alive) {
                    livenessFailures = 0
                } else {
                    livenessFailures += 1
                    Log.w(TAG, "WatchdogService: liveness probe failed (${livenessFailures}/${LIVENESS_FAILURE_THRESHOLD})")
                    if (livenessFailures >= LIVENESS_FAILURE_THRESHOLD && !relaunchInProgress) {
                        livenessFailures = 0
                        Log.w(TAG, "WatchdogService: main process unreachable — relaunching clock")
                        triggerRelaunch("main_unreachable")
                    }
                }
                scheduleLivenessCheck()
            }
        }, "wvclock-liveness").start()
    }

    private fun isMainServerReachable(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://127.0.0.1:${CLOCK_SERVER_PORT}/api/time")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = LIVENESS_PROBE_TIMEOUT_MS
                readTimeout = LIVENESS_PROBE_TIMEOUT_MS
                requestMethod = "GET"
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            conn.responseCode == 200
        } catch (_: Exception) {
            false
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun triggerRelaunch(reason: String) {
        if (relaunchInProgress) return
        relaunchInProgress = true
        Log.w(TAG, "WatchdogService: relaunching MainActivity (reason=$reason)")

        if (!Settings.canDrawOverlays(this)) {
            Log.e(TAG, "WatchdogService: SYSTEM_ALERT_WINDOW not granted — cannot relaunch")
            relaunchInProgress = false
            if (isPowerVr) handler.postDelayed(restartRunnable, RESTART_INTERVAL_MS)
            return
        }

        // Add a 1×1 invisible overlay window.  Having any visible window makes
        // our UID exempt from Android BAL restrictions, so startActivity() will
        // succeed even from a background/FGS process on Samsung One UI.
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val overlayView = View(this).apply { alpha = 0f }
        val params = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.START or Gravity.TOP
            x = 0; y = 0
        }
        try {
            wm.addView(overlayView, params)
            Log.w(TAG, "WatchdogService: overlay window added (BAL exemption active)")
        } catch (e: Exception) {
            Log.e(TAG, "WatchdogService: failed to add overlay", e)
            relaunchInProgress = false
            if (isPowerVr) handler.postDelayed(restartRunnable, RESTART_INTERVAL_MS)
            return
        }

        // Kill the main process — this resets the PowerVR CBUF kernel counter
        // (PowerVR path) and clears a hung main process before relaunching.
        sendBroadcast(Intent(ACTION_KILL_FOR_RESTART).apply { setPackage(packageName) })

        // After the main process has died, launch MainActivity while the
        // overlay is still present to satisfy the BAL visibility requirement.
        handler.postDelayed({
            try {
                val launch = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }

                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val wakeLock = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        PowerManager.ON_AFTER_RELEASE,
                    "WvClock:WatchdogWake"
                )

                try {
                    wakeLock.acquire(10_000L)
                    Log.w(TAG, "WatchdogService: wake lock acquired before relaunch")
                } catch (e: Exception) {
                    Log.e(TAG, "WatchdogService: failed to acquire wake lock", e)
                }

                startActivity(launch)
                Log.w(TAG, "WatchdogService: startActivity(MainActivity) via overlay BAL exemption (reason=$reason)")
            } catch (e: Exception) {
                Log.e(TAG, "WatchdogService: startActivity failed", e)
            }
            // Remove overlay 2 s after launch — plenty of time for BAL check.
            handler.postDelayed({
                try { wm.removeView(overlayView) } catch (_: Exception) {}
                relaunchInProgress = false
                Log.w(TAG, "WatchdogService: overlay window removed")
            }, 2000L)
        }, LAUNCH_DELAY_MS)

        // Re-arm.  Also cancelled+reset by onStartCommand when the freshly
        // launched MainActivity calls startService() again.
        if (isPowerVr) handler.postDelayed(restartRunnable, RESTART_INTERVAL_MS)
    }

    // ------------------------------------------------------------------ foreground notification

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "GPU Watchdog", NotificationManager.IMPORTANCE_MIN)
                        .also { it.setShowBadge(false) }
                )
            }
        }
        val notif = android.app.Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("WV Clock")
            .setContentText("Clock watchdog active")
            .setSmallIcon(android.R.drawable.ic_menu_rotate)
            .build()
        startForeground(NOTIF_ID, notif)
    }

    // ------------------------------------------------------------------ constants

    companion object {
        private const val TAG = "WvClock"
        const val ACTION_KILL_FOR_RESTART = "com.github.mikeseger.wvclock.ACTION_KILL_FOR_RESTART"
        const val EXTRA_IS_POWERVR = "is_power_vr"
        private const val PREFS_NAME = "wvclock_watchdog"
        private const val PREF_IS_POWERVR = "is_power_vr"
        private const val RESTART_INTERVAL_MS = 25 * 60 * 1000L
        private const val LIVENESS_CHECK_INTERVAL_MS = 30 * 1000L
        private const val LIVENESS_FAILURE_THRESHOLD = 2
        private const val LIVENESS_PROBE_TIMEOUT_MS = 800
        private const val CLOCK_SERVER_PORT = 8765
        private const val LAUNCH_DELAY_MS = 1500L
        private const val CHANNEL_ID = "wvclock_watchdog"
        private const val NOTIF_ID = 42
    }
}
