package com.bondnet.service

import android.net.TrafficStats
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks VPN session stats: uptime, bytes transferred, current speed.
 * Uses Android's TrafficStats to get real network usage for the process.
 */
class TunnelStats {

    private val startTimeMs = System.currentTimeMillis()

    // Baseline bytes at tunnel start — we subtract these to get session-only usage
    private val baselineRx = AtomicLong(TrafficStats.getTotalRxBytes().coerceAtLeast(0))
    private val baselineTx = AtomicLong(TrafficStats.getTotalTxBytes().coerceAtLeast(0))

    // For speed calculation — snapshot from last tick
    private var lastTickMs  = startTimeMs
    private var lastTickRx  = baselineRx.get()
    private var lastTickTx  = baselineTx.get()

    private var speedRxBps  = 0L  // bytes/sec download
    private var speedTxBps  = 0L  // bytes/sec upload

    /** Call this every notification update tick to refresh speed */
    fun tick() {
        val now     = System.currentTimeMillis()
        val elapsed = (now - lastTickMs).coerceAtLeast(1)

        val currentRx = TrafficStats.getTotalRxBytes().coerceAtLeast(0)
        val currentTx = TrafficStats.getTotalTxBytes().coerceAtLeast(0)

        speedRxBps = ((currentRx - lastTickRx) * 1000L) / elapsed
        speedTxBps = ((currentTx - lastTickTx) * 1000L) / elapsed

        lastTickMs = now
        lastTickRx = currentRx
        lastTickTx = currentTx
    }

    val uptimeMs get() = System.currentTimeMillis() - startTimeMs

    val sessionRxBytes get() = (TrafficStats.getTotalRxBytes().coerceAtLeast(0) - baselineRx.get()).coerceAtLeast(0)
    val sessionTxBytes get() = (TrafficStats.getTotalTxBytes().coerceAtLeast(0) - baselineTx.get()).coerceAtLeast(0)

    val formattedUptime: String get() {
        val s = uptimeMs / 1000
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    val formattedRx get() = formatBytes(sessionRxBytes)
    val formattedTx get() = formatBytes(sessionTxBytes)
    val formattedSpeedRx get() = formatSpeed(speedRxBps)
    val formattedSpeedTx get() = formatSpeed(speedTxBps)

    companion object {
        fun formatBytes(b: Long) = when {
            b < 1_024L         -> "${b} B"
            b < 1_048_576L     -> "${"%.1f".format(b / 1_024.0)} KB"
            b < 1_073_741_824L -> "${"%.1f".format(b / 1_048_576.0)} MB"
            else               -> "${"%.2f".format(b / 1_073_741_824.0)} GB"
        }
        fun formatSpeed(bps: Long) = when {
            bps < 1_024L         -> "${bps} B/s"
            bps < 1_048_576L     -> "${"%.0f".format(bps / 1_024.0)} KB/s"
            else                 -> "${"%.1f".format(bps / 1_048_576.0)} MB/s"
        }
    }
}
