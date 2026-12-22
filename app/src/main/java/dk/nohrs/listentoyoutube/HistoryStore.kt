package dk.nohrs.listentoyoutube

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

/** The recent links, in memory and in one JSON file. Call it from the main thread. */
class HistoryStore private constructor(file: File) {
    private val file = AtomicFile(file)

    // One write at a time, in order, and not tied to the service or the activity.
    private val writer = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private val _entries = MutableStateFlow(read())
    val entries: StateFlow<List<HistoryEntry>> = _entries.asStateFlow()

    fun put(entry: HistoryEntry) = set(History.put(entries.value, entry))

    fun update(entry: HistoryEntry) = set(History.update(entries.value, entry))

    fun remove(key: String) = set(entries.value.filter { it.key != key })

    fun clear() = set(emptyList())

    private fun set(list: List<HistoryEntry>) {
        if (list == entries.value) return
        _entries.value = list
        writer.launch {
            try {
                val out = file.startWrite()
                try {
                    out.write(History.toJson(list).toByteArray())
                    file.finishWrite(out)
                } catch (e: IOException) {
                    file.failWrite(out)
                    throw e
                }
            } catch (e: IOException) {
                Log.w("HistoryStore", "Could not save the history", e)
            }
        }
    }

    private fun read(): List<HistoryEntry> = try {
        if (file.baseFile.exists()) History.fromJson(file.readFully().decodeToString()) else emptyList()
    } catch (e: Exception) {
        Log.w("HistoryStore", "Damaged history file, starting over", e)
        emptyList()
    }

    companion object {
        @Volatile
        private var instance: HistoryStore? = null

        fun get(context: Context): HistoryStore = instance ?: synchronized(this) {
            instance ?: HistoryStore(File(context.applicationContext.filesDir, "history.json")).also { instance = it }
        }
    }
}
