package com.bitchat.android.nostr

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * GeohashAliasRegistry
 * - Global, thread-safe registry for alias->Nostr pubkey mappings (e.g., nostr_<pub16> -> pubkeyHex)
 * - Persisted to SharedPreferences to survive app restarts.
 */
object GeohashAliasRegistry {
    private val map: MutableMap<String, String> = ConcurrentHashMap()
    private const val PREFS_NAME = "geohash_alias_registry"
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        if (prefs == null) {
            prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            loadFromPrefs()
        }
    }

    private fun loadFromPrefs() {
        prefs?.let { p ->
            val allEntries = p.all
            for ((key, value) in allEntries) {
                if (key is String && value is String) {
                    map[key] = value
                }
            }
        }
    }

    private fun sanitizeKey(key: String): String {
        return key.trim().lowercase()
            .removePrefix("contact_")
            .removePrefix("nostr_")
            .removePrefix("nostr:")
    }

    fun put(alias: String, pubkeyHex: String) {
        val trimmed = alias.trim()
        val lower = trimmed.lowercase()
        val clean = sanitizeKey(lower)
        val pub = pubkeyHex.trim().lowercase()

        map[trimmed] = pub
        map[lower] = pub
        map[clean] = pub
        if (clean.length >= 16) {
            map[clean.take(16)] = pub
        }
        prefs?.edit()
            ?.putString(trimmed, pub)
            ?.putString(lower, pub)
            ?.putString(clean, pub)
            ?.apply()
    }

    fun putNickname(key: String, nickname: String) {
        val nick = nickname.trim()
        if (nick.isBlank()) return
        val raw = key.trim().lowercase()
        val clean = sanitizeKey(raw)
        val existing = map["nick_$raw"] ?: map["nick_$clean"] ?: (if (clean.length >= 16) map["nick_${clean.take(16)}"] else null)
        // Never overwrite a verified email with a generic nickname like Trekker_XXXX
        if (existing != null && existing.contains("@") && !nick.contains("@")) {
            return
        }

        map["nick_$raw"] = nick
        map["nick_$clean"] = nick
        if (clean.length >= 16) {
            map["nick_${clean.take(16)}"] = nick
        }
        if (nick.contains("@")) {
            put(nick, key)
            put(nick, clean)
        }
        prefs?.edit()
            ?.putString("nick_$raw", nick)
            ?.putString("nick_$clean", nick)
            ?.apply()
    }

    fun get(alias: String): String? {
        val trimmed = alias.trim()
        val lower = trimmed.lowercase()
        val clean = sanitizeKey(lower)
        return map[trimmed]
            ?: map[lower]
            ?: map[clean]
            ?: (if (clean.length >= 16) map[clean.take(16)] else null)
    }

    fun getNickname(key: String): String? {
        val raw = key.trim().lowercase()
        val clean = sanitizeKey(raw)
        val direct = map["nick_$raw"]
            ?: map["nick_$clean"]
            ?: (if (clean.length >= 16) map["nick_${clean.take(16)}"] else null)
        if (direct != null && direct.contains("@")) return direct

        val mappedTarget = get(raw) ?: get(clean)
        if (mappedTarget != null && mappedTarget != raw && mappedTarget != clean) {
            val targetNick = map["nick_$mappedTarget"] ?: map["nick_${sanitizeKey(mappedTarget)}"]
            if (targetNick != null) return targetNick
        }
        return direct
    }

    fun contains(alias: String): Boolean = get(alias) != null

    fun snapshot(): Map<String, String> = HashMap(map)

    fun clear() {
        map.clear()
        prefs?.edit()?.clear()?.apply()
    }
}
