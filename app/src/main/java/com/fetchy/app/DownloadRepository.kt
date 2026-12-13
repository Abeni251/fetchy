package com.fetchy.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** Single source of truth for the download list. Persisted as JSON so queues survive app restarts. */
class DownloadRepository(private val file: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private val _items = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = _items

    init {
        runCatching {
            if (file.exists()) {
                val saved = json.decodeFromString<List<DownloadItem>>(file.readText())
                // Anything that was mid-flight when the process died comes back as paused.
                _items.value = saved.map {
                    if (it.status == Status.DOWNLOADING || it.status == Status.QUEUED) {
                        it.copy(status = Status.PAUSED, speedBps = 0)
                    } else it
                }
            }
        }
    }

    fun get(id: String): DownloadItem? = _items.value.firstOrNull { it.id == id }

    fun add(item: DownloadItem) {
        _items.update { listOf(item) + it }
        save()
    }

    fun update(id: String, persist: Boolean = true, block: (DownloadItem) -> DownloadItem) {
        _items.update { list -> list.map { if (it.id == id) block(it) else it } }
        if (persist) save()
    }

    fun remove(id: String) {
        _items.update { list -> list.filterNot { it.id == id } }
        save()
    }

    private fun save() {
        synchronized(lock) {
            runCatching {
                val tmp = File(file.path + ".tmp")
                tmp.writeText(json.encodeToString(_items.value))
                tmp.renameTo(file)
            }
        }
    }
}
