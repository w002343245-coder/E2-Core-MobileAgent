package com.agent.lite.screen

/**
 * Thread-safe lease coordinator for Android 13+ offscreen VirtualDisplays.
 * Guarantees at most one active VirtualDisplay at a time, prevents late open completions
 * from leaking after cancellation, and auto-expires idle displays.
 */
internal class VirtualDisplayLease<T>(
    private val clockMillis: () -> Long,
    private val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS
) {
    private var activeLeaseId: Long = 0L
    private var openingLeaseId: Long = 0L
    private var retiredCutoffId: Long = 0L
    private var instance: T? = null
    private var lastTouchMillis: Long = 0L

    @Synchronized
    fun begin(leaseId: Long): T? {
        require(leaseId > 0L) { "leaseId must be > 0" }
        val evicted = instance
        instance = null
        activeLeaseId = 0L
        openingLeaseId = if (leaseId > retiredCutoffId) leaseId else 0L
        lastTouchMillis = clockMillis()
        return evicted
    }

    @Synchronized
    fun attach(leaseId: Long, created: T): Boolean {
        if (openingLeaseId != leaseId || leaseId <= retiredCutoffId) {
            return false
        }
        openingLeaseId = 0L
        activeLeaseId = leaseId
        instance = created
        lastTouchMillis = clockMillis()
        return true
    }

    @Synchronized
    fun acquire(leaseId: Long): T {
        val cur = instance
        check(cur != null && activeLeaseId == leaseId) {
            "Virtual display lease $leaseId is not active"
        }
        lastTouchMillis = clockMillis()
        return cur
    }

    @Synchronized
    fun retire(leaseId: Long): T? {
        if (leaseId == Long.MAX_VALUE) {
            retiredCutoffId = Long.MAX_VALUE
            openingLeaseId = 0L
            activeLeaseId = 0L
            return instance.also { instance = null }
        }
        if (leaseId > retiredCutoffId) {
            retiredCutoffId = leaseId
        }
        if (openingLeaseId == leaseId) {
            openingLeaseId = 0L
        }
        if (activeLeaseId == leaseId) {
            activeLeaseId = 0L
            return instance.also { instance = null }
        }
        return null
    }

    @Synchronized
    fun expire(): T? {
        val cur = instance ?: return null
        if (clockMillis() - lastTouchMillis < idleTimeoutMillis) return null
        activeLeaseId = 0L
        instance = null
        return cur
    }

    @Synchronized
    fun currentDisplay(): T? = instance

    @Synchronized
    fun isActive(leaseId: Long): Boolean =
        leaseId > 0L && instance != null && activeLeaseId == leaseId

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MILLIS = 120_000L
    }
}
