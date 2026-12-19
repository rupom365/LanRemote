package dev.rupom.lanremote.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import java.util.UUID

/**
 * Persists the list of saved computers as a small JSON array in private SharedPreferences.
 * Passwords are never stored here; see [SecretStore].
 */
class ComputerStore private constructor(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("computers", Context.MODE_PRIVATE)

    private val settings = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val lock = Any()
    private val state = MutableStateFlow(load())

    val computers: StateFlow<List<Computer>> = state.asStateFlow()

    fun get(id: String): Computer? = state.value.firstOrNull { it.id == id }

    fun find(host: String, port: Int): Computer? =
        state.value.firstOrNull { it.port == port && it.host.equals(host, ignoreCase = true) }

    /** Inserts [computer], or replaces the saved entry with the same id. */
    fun upsert(computer: Computer) = mutate { list ->
        val index = list.indexOfFirst { it.id == computer.id }
        if (index >= 0) list.toMutableList().also { it[index] = computer } else list + computer
    }

    /** Applies [transform] to the saved computer with [id], if it still exists. */
    fun update(id: String, transform: (Computer) -> Computer) = mutate { list ->
        list.map { if (it.id == id) transform(it) else it }
    }

    fun applyDefaultPort(port: Int) = mutate { list -> list.map { it.resolvePorts(port) } }

    fun remove(id: String) = mutate { list -> list.filterNot { it.id == id } }

    private fun mutate(block: (List<Computer>) -> List<Computer>) {
        synchronized(lock) {
            val current = state.value
            val next = block(current)
            if (next == current) return
            val array = JSONArray()
            next.forEach { array.put(it.toJson()) }
            prefs.edit().putString(KEY_LIST, array.toString()).apply()
            state.value = next
        }
    }

    private fun load(): List<Computer> {
        val raw = prefs.getString(KEY_LIST, null) ?: return emptyList()
        return try {
            val defaultPort = settings.getInt("port", Computer.DEFAULT_PORT)
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                array.optJSONObject(index)?.let { Computer.fromJson(it, defaultPort) }
            }
        } catch (_: JSONException) {
            emptyList()
        }
    }

    companion object {
        private const val KEY_LIST = "list"

        @Volatile
        private var instance: ComputerStore? = null

        fun get(context: Context): ComputerStore =
            instance ?: synchronized(this) {
                instance ?: ComputerStore(context.applicationContext).also { instance = it }
            }

        fun newId(): String = UUID.randomUUID().toString()
    }
}
