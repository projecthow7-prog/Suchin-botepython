package com.keepalive.app.browser.service

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

interface SystemLockDriver {
    val isWakeLockHeld: Boolean
    val isWifiLockHeld: Boolean
    fun acquireWakeLock()
    fun releaseWakeLock()
    fun acquireWifiLock()
    fun releaseWifiLock()
}

class AndroidSystemLockDriver(context: Context) : SystemLockDriver {

    private val appContext = context.applicationContext

    private val wakeLock: PowerManager.WakeLock by lazy {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KeepAliveBrowser::DaemonWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    private val wifiLock: WifiManager.WifiLock by lazy {
        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wm.createWifiLock(mode, "KeepAliveBrowser::DaemonWifiLock").apply {
            setReferenceCounted(false)
        }
    }

    override val isWakeLockHeld: Boolean
        get() = wakeLock.isHeld

    override val isWifiLockHeld: Boolean
        get() = wifiLock.isHeld

    override fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire()
        }
    }

    override fun releaseWakeLock() {
        if (wakeLock.isHeld) {
            wakeLock.release()
        }
    }

    override fun acquireWifiLock() {
        if (!wifiLock.isHeld) {
            wifiLock.acquire()
        }
    }

    override fun releaseWifiLock() {
        if (wifiLock.isHeld) {
            wifiLock.release()
        }
    }
}

class KeepAliveLockManager(private val driver: SystemLockDriver) {

    private val lock = Any()
    private var currentlyHeld: Boolean = false

    val isHoldingLocks: Boolean
        get() = synchronized(lock) { currentlyHeld }

    /**
     * Holds PARTIAL_WAKE_LOCK + WifiLock whenever at least one keep-alive tab is active
     * and the daemon is not paused. Releases immediately when count drops to 0 or paused.
     */
    fun syncState(keepAliveTabCount: Int, paused: Boolean) {
        val shouldHold = keepAliveTabCount > 0 && !paused
        synchronized(lock) {
            if (shouldHold && !currentlyHeld) {
                driver.acquireWakeLock()
                driver.acquireWifiLock()
                currentlyHeld = true
            } else if (!shouldHold && currentlyHeld) {
                driver.releaseWifiLock()
                driver.releaseWakeLock()
                currentlyHeld = false
            }
        }
    }

    fun releaseAll() {
        synchronized(lock) {
            if (driver.isWifiLockHeld) {
                driver.releaseWifiLock()
            }
            if (driver.isWakeLockHeld) {
                driver.releaseWakeLock()
            }
            currentlyHeld = false
        }
    }
}
