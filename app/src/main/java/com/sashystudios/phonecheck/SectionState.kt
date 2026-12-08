package com.sashystudios.phonecheck

import android.content.Context

/**
 * Which collapsible sections are open. Device is pinned and is not part of this.
 * Only the open set is kept; anything not in it is closed. With nothing saved yet,
 * every section is closed (Device is pinned and not tracked here).
 */
class SectionState private constructor(private val open: MutableSet<String>) {

    companion object {
        const val BATTERY = "battery"

        /** Every collapsible section, in screen order. */
        val ALL: List<String> = listOf(
            BATTERY, "processor", "gpu", "ram", "storage", "display", "cameras",
            "network", "audio", "codecs", "sensors", "hardware", "diagnostics"
        )

        val DEFAULT_OPEN: Set<String> = emptySet()

        private const val PREFS_NAME = "phonecheck_prefs"
        private const val KEY_OPEN = "open_sections_v1"

        fun defaults(): SectionState = SectionState(DEFAULT_OPEN.toMutableSet())

        /** Rebuilds a state from its saved text. Null (nothing saved) gives the defaults. Unknown ids are dropped. */
        fun fromStorage(saved: String?): SectionState {
            if (saved == null) return defaults()
            val ids = saved.split(',').map { it.trim() }.filter { it in ALL }
            return SectionState(ids.toMutableSet())
        }

        fun load(context: Context): SectionState =
            fromStorage(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_OPEN, null))
    }

    fun isOpen(id: String): Boolean = id in open

    fun setOpen(id: String, isOpen: Boolean) {
        if (id !in ALL) return
        if (isOpen) open.add(id) else open.remove(id)
    }

    fun expandAll() {
        open.addAll(ALL)
    }

    fun collapseAll() {
        open.clear()
    }

    /** The open ids in screen order, comma separated. An empty string means all closed (not "never saved"). */
    fun toStorage(): String = ALL.filter { it in open }.joinToString(",")

    fun save(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_OPEN, toStorage()).apply()
    }
}
