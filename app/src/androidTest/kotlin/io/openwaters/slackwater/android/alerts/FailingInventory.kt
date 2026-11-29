package io.openwaters.slackwater.android.alerts

import android.content.SharedPreferences

/**
 * Alarm inventory whose commits fail while [failing] is set. As in Android's SharedPreferencesImpl, a failed commit
 * still changes what later reads return, while the file, [disk], keeps what was last saved. A new instance over the
 * same [disk] is the inventory a fresh process reads.
 */
internal class FailingInventory(private val disk: SharedPreferences) : SharedPreferences by disk {
    @Volatile var failing = false
    /** How many of the next commits fail, whatever [failing] says. */
    @Volatile var failNext = 0
    @Volatile var failed = 0
    private val memory = mutableMapOf<String, Set<String>?>()

    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(memory) {
        if (key != null && key in memory) memory[key]?.toMutableSet() ?: defValues else disk.getStringSet(key, defValues)
    }

    override fun edit(): SharedPreferences.Editor = Editor(disk.edit())

    private inner class Editor(private val editor: SharedPreferences.Editor) : SharedPreferences.Editor by editor {
        private val changes = mutableMapOf<String, Set<String>?>()

        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
            changes[checkNotNull(key)] = values?.toSet()
        }

        override fun commit(): Boolean = synchronized(memory) {
            if (failing || failNext > 0) {
                if (failNext > 0) failNext--
                memory.putAll(changes)
                failed++
                return false
            }
            changes.forEach { (key, values) -> editor.putStringSet(key, values?.toMutableSet()) }
            editor.commit().also { if (it) memory.keys.removeAll(changes.keys) }
        }
    }
}
