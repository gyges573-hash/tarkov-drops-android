package com.tarkovdrops.auto.data

import android.content.Context
import android.content.SharedPreferences

class AppPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var preferredStreamersRaw: String
        get() = prefs.getString(KEY_PREFERRED_STREAMERS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PREFERRED_STREAMERS, value.trim()).apply()

    fun preferredStreamersList(): List<String> =
        preferredStreamersRaw
            .split(",", "\n", " ")
            .map { it.trim().lowercase().removePrefix("@") }
            .filter { it.matches(Regex("^[a-z0-9_]{2,30}$")) }
            .distinct()

    var wifiOnly: Boolean
        get() = prefs.getBoolean(KEY_WIFI_ONLY, false)
        set(value) = prefs.edit().putBoolean(KEY_WIFI_ONLY, value).apply()

    var showPreview: Boolean
        get() = prefs.getBoolean(KEY_SHOW_PREVIEW, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_PREVIEW, value).apply()

    var autoClaimDrops: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CLAIM_DROPS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CLAIM_DROPS, value).apply()

    var lastNotifiedCampaignKey: String
        get() = prefs.getString(KEY_LAST_NOTIFIED_CAMPAIGN, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_NOTIFIED_CAMPAIGN, value).apply()

    var targetGame: TargetGame
        get() = TargetGame.fromPref(prefs.getString(KEY_TARGET_GAME, TargetGame.BOTH.prefValue))
        set(value) = prefs.edit().putString(KEY_TARGET_GAME, value.prefValue).apply()

    // "unknown" | "linked" | "unlinked"
    var bsgLinkState: String
        get() = prefs.getString(KEY_BSG_LINK_STATE, "unknown") ?: "unknown"
        set(value) = prefs.edit().putString(KEY_BSG_LINK_STATE, value).apply()

    var bsgLinkedLabel: String
        get() = prefs.getString(KEY_BSG_LINKED_LABEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_BSG_LINKED_LABEL, value).apply()

    var permissionIntroShown: Boolean
        get() = prefs.getBoolean(KEY_PERM_INTRO_SHOWN, false)
        set(value) = prefs.edit().putBoolean(KEY_PERM_INTRO_SHOWN, value).apply()

    var lastAutoUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_AUTO_UPDATE_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_AUTO_UPDATE_MS, value).apply()

    var totalClaimedCount: Int
        get() = prefs.getInt(KEY_CLAIMED_COUNT, 0)
        set(value) = prefs.edit().putInt(KEY_CLAIMED_COUNT, value).apply()

    fun incrementClaimedCount(delta: Int): Int {
        val next = totalClaimedCount + delta
        totalClaimedCount = next
        return next
    }

    /**
     * Records a claimed reward key and returns true ONLY if it has not been counted
     * within the last 20 minutes (blocks duplicate re-counts of the same drop while
     * still allowing multiple same-named Tarkov drops earned 30m–2h apart).
     */
    fun recordClaimedRewardKeyIfNew(rawKey: String): Boolean {
        val key = rawKey.trim().lowercase().replace(Regex("\\s+"), " ").take(80)
        if (key.isBlank()) return true
        val now = System.currentTimeMillis()
        val cutoff = now - 20 * 60 * 1000L
        val existing = prefs.getStringSet(KEY_CLAIMED_REWARD_KEYS, emptySet()) ?: emptySet()
        val fresh = mutableSetOf<String>()
        var alreadySeen = false
        for (entry in existing) {
            val sep = entry.indexOf('|')
            if (sep <= 0) continue
            val ts = entry.substring(0, sep).toLongOrNull() ?: continue
            val k = entry.substring(sep + 1)
            if (ts >= cutoff) {
                fresh.add(entry)
                if (k == key) alreadySeen = true
            }
        }
        if (alreadySeen) return false
        fresh.add("$now|$key")
        prefs.edit().putStringSet(KEY_CLAIMED_REWARD_KEYS, fresh).apply()
        return true
    }

    fun resetClaimedCount() {
        prefs.edit()
            .putInt(KEY_CLAIMED_COUNT, 0)
            .remove(KEY_CLAIMED_REWARD_KEYS)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "tarkov_drops_prefs"
        private const val KEY_PREFERRED_STREAMERS = "preferred_streamers"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_SHOW_PREVIEW = "show_preview"
        private const val KEY_AUTO_CLAIM_DROPS = "auto_claim_drops"
        private const val KEY_LAST_NOTIFIED_CAMPAIGN = "last_notified_campaign"
        private const val KEY_TARGET_GAME = "target_game"
        private const val KEY_BSG_LINK_STATE = "bsg_link_state"
        private const val KEY_BSG_LINKED_LABEL = "bsg_linked_label"
        private const val KEY_PERM_INTRO_SHOWN = "perm_intro_shown"
        private const val KEY_LAST_AUTO_UPDATE_MS = "last_auto_update_ms"
        private const val KEY_CLAIMED_COUNT = "claimed_count"
        private const val KEY_CLAIMED_REWARD_KEYS = "claimed_reward_keys"
    }
}
