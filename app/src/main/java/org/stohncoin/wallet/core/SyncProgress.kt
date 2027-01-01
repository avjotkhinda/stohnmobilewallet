package org.stohncoin.wallet.core

import java.util.Locale

/**
 * Sync completion derived from Core's own block and header counters.
 *
 * Kept pure and separate from [NodeController] so the awkward states — a node that has not heard a
 * header yet, headers arriving faster than blocks, a node that already finished — are unit tested
 * instead of being eyeballed on a device. Integer arithmetic only, so the percentage on screen can
 * never disagree with the two counters printed next to it.
 */
object SyncProgress {
    /**
     * Whole percent of headers whose blocks are already validated, or null while Core has not
     * reported a header count. Blocks ahead of headers (validation outrunning header download)
     * reads as complete rather than as a percentage above 100.
     */
    fun percent(blocks: Long, headers: Long): Int? {
        if (headers <= 0L) return null
        if (blocks <= 0L) return 0
        if (blocks >= headers) return 100
        return (blocks * 100L / headers).toInt().coerceIn(0, 100)
    }

    /** Blocks still to download, or null when the target is unknown. Never negative. */
    fun remaining(blocks: Long, headers: Long): Long? {
        if (headers <= 0L) return null
        return (headers - blocks).coerceAtLeast(0L)
    }

    /** True while headers are still ahead of blocks, which is what "syncing" means here. */
    fun isSyncing(blocks: Long, headers: Long): Boolean = headers > 0L && blocks < headers
}

/**
 * Sync speed measured from two block-count samples taken at known monotonic times.
 *
 * Kept pure so the rate and its formatting are unit tested instead of being re-derived in the UI.
 */
object SyncSpeed {
    /** Blocks per second between two samples, or null before there are two usable samples. */
    fun blocksPerSecond(
        previousBlocks: Long?,
        previousAtMillis: Long?,
        currentBlocks: Long,
        currentAtMillis: Long
    ): Double? {
        if (previousBlocks == null || previousAtMillis == null) return null
        val elapsedMillis = currentAtMillis - previousAtMillis
        if (elapsedMillis <= 0L) return null
        val blocks = currentBlocks - previousBlocks
        // A chain reset or reorg can move the count backwards; one tick without a rate is safer
        // than showing a negative speed.
        if (blocks < 0L) return null
        return blocks * 1000.0 / elapsedMillis.toDouble()
    }

    /**
     * Blocks per second averaged over a rolling list of samples, or null before two usable samples.
     * Averaging several three-second samples keeps a single fast burst from making the readout jump.
     */
    fun blocksPerSecond(samples: List<Pair<Long, Long>>): Double? {
        if (samples.size < 2) return null
        val first = samples.first()
        val last = samples.last()
        val elapsedMillis = last.second - first.second
        if (elapsedMillis <= 0L) return null
        val blocks = last.first - first.first
        if (blocks < 0L) return null
        return blocks * 1000.0 / elapsedMillis.toDouble()
    }

    /** One-decimal readout for the Node Status screen, with a dash when no rate exists yet. */
    fun format(blocksPerSecond: Double?): String =
        if (blocksPerSecond == null) "—"
        else String.format(Locale.US, "%.1f blocks/s", blocksPerSecond.coerceAtLeast(0.0))
}
