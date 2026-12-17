package com.logoremover.app

import kotlinx.coroutines.flow.MutableStateFlow

/** Shared log + running state, so the screen can reconnect to a service that kept running in the background. */
object LogBus {
    private val sb = StringBuilder()
    val text = MutableStateFlow("")
    val running = MutableStateFlow(false)

    @Synchronized
    fun clear() {
        sb.setLength(0)
        text.value = ""
    }

    @Synchronized
    fun append(msg: String) {
        sb.append(msg).append('\n')
        if (sb.length > 30000) sb.delete(0, sb.length - 20000)
        text.value = sb.toString()
    }
}
