package com.github.libretube.services

/**
 * fork: which downloads carry on by themselves.
 *
 * A download that isn't running is in one of three states. Held: the user paused it, or YouTube
 * keeps refusing it, and only the user starts it again. Waiting: it lost its connection and goes on
 * once there is Wi-Fi. In neither list: it is in line for a free slot.
 */
class DownloadWaitList {
    enum class Change {
        NONE,

        /** The phone went from Wi-Fi to mobile data: what is running has to wait for Wi-Fi. */
        STOP_RUNNING,

        /** There is Wi-Fi again: what waited can go on. */
        CARRY_ON
    }

    private data class Connection(val network: Any, val metered: Boolean, val validated: Boolean)

    private val held = mutableSetOf<Int>()
    private val waiting = linkedSetOf<Int>()
    private var connection: Connection? = null

    @Synchronized
    fun hold(id: Int) {
        waiting.remove(id)
        held.add(id)
    }

    @Synchronized
    fun waitForConnection(id: Int) {
        held.remove(id)
        waiting.add(id)
    }

    @Synchronized
    fun release(id: Int) {
        held.remove(id)
        waiting.remove(id)
    }

    /** Whether the download may start as soon as there is a free slot for it. */
    @Synchronized
    fun isInLine(id: Int) = id !in held && id !in waiting

    @Synchronized
    fun isWaiting(id: Int) = id in waiting

    @Synchronized
    fun hasWaiting() = waiting.isNotEmpty()

    @Synchronized
    fun waiting() = waiting.toList()

    /**
     * The phone's connection is now [network]. Called for every little change of it, such as the
     * signal strength, so only a change that matters is answered with something to do.
     */
    @Synchronized
    fun onConnection(network: Any, metered: Boolean, validated: Boolean): Change {
        val before = connection
        val now = Connection(network, metered, validated)
        connection = now
        return when {
            now == before -> Change.NONE
            !metered -> Change.CARRY_ON
            // started by hand on mobile data goes on, only the switch away from Wi-Fi stops it
            before?.metered == false -> Change.STOP_RUNNING
            else -> Change.NONE
        }
    }
}
