package com.jegly.offlineLLM.utils

import java.io.File

object CpuInfo {

    /**
     * Threads to generate with by default: the fast cores, 2 to 4 of them. Every layer waits
     * for the slowest thread, so a little core in the mix sets the pace for all of them, and
     * past about four threads memory bandwidth is the limit.
     */
    val defaultThreads: Int by lazy {
        val cores = Runtime.getRuntime().availableProcessors()
        val capacities = (0 until cores).mapNotNull { cpu ->
            // The kernel's relative core speed, 1024 being the fastest core.
            runCatching {
                File("/sys/devices/system/cpu/cpu$cpu/cpu_capacity").readText().trim().toInt()
            }.getOrNull()
        }
        defaultThreads(cores, capacities)
    }

    internal fun defaultThreads(cores: Int, capacities: List<Int>): Int {
        // Offline cores have no readable capacity; don't guess from a partial picture.
        if (cores <= 0 || capacities.size < cores) return (cores / 2).coerceIn(2, 4)
        val fastest = capacities.max()
        return capacities.count { it * 10 >= fastest * 4 }.coerceIn(2, 4)
    }
}
