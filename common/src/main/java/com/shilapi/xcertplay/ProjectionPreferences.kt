package com.shilapi.xcertplay

import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.WeakHashMap

/**
 * The APK's default process is the only writer of the projection preference files.
 * CarPlay reads a per-file snapshot and submits just the keys touched by each editor.
 */
internal class ProjectionPreferences private constructor(
    private val context: Context,
    private val name: String
) : SharedPreferences {
    private val listeners = WeakHashMap<OnSharedPreferenceChangeListener, Boolean>()
    private val uri = CarPlayProcess.uri(context)
    private var snapshot = Bundle()

    init {
        context.contentResolver.registerContentObserver(uri.buildUpon().appendPath(name).build(), false,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    refresh()
                }
            })
        refresh()
    }

    private fun call(method: String, changes: Bundle? = null): Bundle? = try {
        context.contentResolver.call(uri, method, name, changes)
    } catch (error: RuntimeException) {
        // Keep the last snapshot if the settings process exits during an IPC.
        ProjectionDiagnostics.record("CarPlay", "preferences=$method error=" + error.javaClass.simpleName)
        null
    }

    private fun refresh() {
        val changed = synchronized(this) {
            val next = call("read") ?: return
            val keys = (snapshot.keySet() + next.keySet()).filter { snapshot[it] != next[it] }
            snapshot = next
            keys
        }
        if (changed.isEmpty()) return
        val copy = synchronized(listeners) { listeners.keys.toList() }
        val notify = Runnable {
            changed.forEach { key -> copy.forEach { it.onSharedPreferenceChanged(this, key) } }
            if (name == "xcertplay_airplay") AirPlayPersistence.overlaySettingsListener?.invoke()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) notify.run()
        else Handler(Looper.getMainLooper()).post(notify)
    }

    @Synchronized private fun value(key: String?): Any? = snapshot[key]
    override fun contains(key: String?) = value(key) != null
    override fun getBoolean(key: String?, defValue: Boolean) = value(key) as Boolean? ?: defValue
    override fun getFloat(key: String?, defValue: Float) = value(key) as Float? ?: defValue
    override fun getInt(key: String?, defValue: Int) = value(key) as Int? ?: defValue
    override fun getLong(key: String?, defValue: Long) = value(key) as Long? ?: defValue
    override fun getString(key: String?, defValue: String?) = value(key) as String? ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (value(key) as? List<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues

    @Synchronized override fun getAll(): MutableMap<String, *> =
        snapshot.keySet().associateWithTo(mutableMapOf()) { key ->
            val value = snapshot[key]
            if (value is List<*>) value.toSet() else value
        }

    override fun registerOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners[listener] = true }
    }

    override fun unregisterOnSharedPreferenceChangeListener(listener: OnSharedPreferenceChangeListener) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    override fun edit(): SharedPreferences.Editor = Editor()

    private inner class Editor : SharedPreferences.Editor {
        private var reset = false
        private val updates = Bundle()
        override fun clear() = apply { reset = true }
        override fun remove(key: String?) = putString(key, null)
        override fun putBoolean(key: String?, value: Boolean) = apply { updates.putBoolean(key, value) }
        override fun putFloat(key: String?, value: Float) = apply { updates.putFloat(key, value) }
        override fun putInt(key: String?, value: Int) = apply { updates.putInt(key, value) }
        override fun putLong(key: String?, value: Long) = apply { updates.putLong(key, value) }
        override fun putString(key: String?, value: String?) = apply { updates.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
            updates.putStringArrayList(key, values?.let { ArrayList(it) })
        }

        override fun commit() = submit(true)
        override fun apply() { submit(false) }

        private fun submit(commit: Boolean): Boolean {
            val changes = Bundle().apply {
                putBoolean("clear", reset)
                putBoolean("commit", commit)
                putBundle("keys", Bundle(updates))
            }
            updates.clear()
            reset = false
            val response = call("update", changes)
            refresh()
            return response?.getBoolean("saved") == true
        }
    }

    companion object {
        private val clients = mutableMapOf<String, ProjectionPreferences>()
        private val observers = mutableMapOf<String, OnSharedPreferenceChangeListener>()
        private fun shared(name: String) = name == "xcertplay_airplay" || name == "diplay" ||
            name.startsWith("diplay_") || name == "pioneer-adapter" || name == "camry-boot-hotspot" || name == "connection_analytics_v1"

        @Synchronized fun forCarPlay(context: Context, name: String?): ProjectionPreferences? {
            if (!CarPlayProcess.remote || name == null || !shared(name)) return null
            return clients.getOrPut(name) { ProjectionPreferences(context.applicationContext, name) }
        }

        fun refreshAll() {
            val copy = synchronized(this) { clients.values.toList() }
            copy.forEach { it.refresh() }
        }

        @android.annotation.SuppressLint("ApplySharedPref")
        fun serve(context: Context, name: String, changes: Bundle?): Bundle {
            require(shared(name) && '/' !in name)
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            synchronized(observers) {
                observers.getOrPut(name) {
                    val uri = CarPlayProcess.uri(context).buildUpon().appendPath(name).build()
                    OnSharedPreferenceChangeListener { _, _ -> context.contentResolver.notifyChange(uri, null) }
                        .also(prefs::registerOnSharedPreferenceChangeListener)
                }
            }
            if (changes == null) return Bundle().apply {
                for ((key, value) in prefs.all) {
                    when (value) {
                        is Boolean -> putBoolean(key, value)
                        is Float -> putFloat(key, value)
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is String -> putString(key, value)
                        is Set<*> -> putStringArrayList(key, ArrayList(value.filterIsInstance<String>()))
                    }
                }
            }
            val editor = prefs.edit()
            if (changes.getBoolean("clear")) editor.clear()
            val updates = requireNotNull(changes.getBundle("keys"))
            for (key in updates.keySet()) {
                when (val value = updates[key]) {
                    null -> editor.remove(key)
                    is Boolean -> editor.putBoolean(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is String -> editor.putString(key, value)
                    is List<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                    else -> error("Unsupported preference type")
                }
            }
            // Preserve the editor caller's synchronous commit result across Binder.
            val saved = if (changes.getBoolean("commit")) editor.commit() else {
                editor.apply()
                true
            }
            return Bundle().apply { putBoolean("saved", saved) }
        }
    }
}
