package com.bitchat.android.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object MessageRoutingLogTracker {
    private val memoryLogs = ConcurrentHashMap<String, MutableList<String>>()
    private val _logs = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    val logs: StateFlow<Map<String, List<String>>> = _logs.asStateFlow()

    private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun log(messageId: String?, text: String, isError: Boolean = false) {
        if (messageId.isNullOrBlank()) return
        val time = timeFormatter.format(Date())
        val prefix = if (isError) "⚠️ [$time] " else "[$time] "
        val entry = "$prefix$text"

        val list = memoryLogs.computeIfAbsent(messageId) { mutableListOf() }
        synchronized(list) {
            list.add(entry)
        }
        _logs.value = memoryLogs.mapValues { it.value.toList() }
    }

    fun getLogs(messageId: String): List<String> = memoryLogs[messageId]?.toList() ?: emptyList()
}
