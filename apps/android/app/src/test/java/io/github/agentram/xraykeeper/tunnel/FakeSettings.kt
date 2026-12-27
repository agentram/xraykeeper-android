package io.github.agentram.xraykeeper.tunnel

import android.content.SharedPreferences
import java.lang.reflect.Proxy

/** Settings in memory with the calls that the app needs. */
internal class FakeSettings(vararg saved: Pair<String, Any>) : SharedPreferences by unused() {
    val values = mutableMapOf(*saved)

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, default: MutableSet<String>?) = (values[key] as Set<String>?)?.toMutableSet() ?: default
    override fun getString(key: String, default: String?) = values[key] as String? ?: default
    override fun getBoolean(key: String, default: Boolean) = values[key] as Boolean? ?: default
    override fun getLong(key: String, default: Long) = values[key] as Long? ?: default

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by unused() {
        private val next = mutableMapOf<String, Any>()
        override fun putStringSet(key: String, value: MutableSet<String>?) = apply { next[key] = value!!.toSet() }
        override fun putString(key: String, value: String?) = apply { next[key] = value!! }
        override fun putBoolean(key: String, value: Boolean) = apply { next[key] = value }
        override fun putLong(key: String, value: Long) = apply { next[key] = value }
        override fun apply() { values += next }
        override fun commit(): Boolean { values += next; return true }
    }
}

/** An interface whose calls all fail, to delegate the ones that a test does not expect. */
private inline fun <reified T> unused(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error(method.name) } as T
