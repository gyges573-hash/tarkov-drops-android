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

    var autoWakeEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_WAKE_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_WAKE_ENABLED, value).apply()

    var knownCampaignEndMs: Long
        get() = prefs.getLong(KEY_KNOWN_CAMPAIGN_END_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_KNOWN_CAMPAIGN_END_MS, value).apply()

    var nextAutoWakeMs: Long
        get() = prefs.getLong(KEY_NEXT_AUTO_WAKE_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_NEXT_AUTO_WAKE_MS, value).apply()

    var nextAutoWakeReason: String
        get() = prefs.getString(KEY_NEXT_AUTO_WAKE_REASON, "") ?: ""
        set(value) = prefs.edit().putString(KEY_NEXT_AUTO_WAKE_REASON, value).apply()

    var completedCampaignSignature: String
        get() = prefs.getString(KEY_COMPLETED_CAMPAIGN_SIG, "") ?: ""
        set(value) = prefs.edit().putString(KEY_COMPLETED_CAMPAIGN_SIG, value).apply()

    var completedCampaignEndMs: Long
        get() = prefs.getLong(KEY_COMPLETED_CAMPAIGN_END_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_COMPLETED_CAMPAIGN_END_MS, value).apply()

    // Local date key (yyyy-MM-dd) when the user completed all watchable drops for that day
    var completedDayKey: String
        get() = prefs.getString(KEY_COMPLETED_DAY_KEY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_COMPLETED_DAY_KEY, value).apply()

    // GQL campaign IDs observed as completed on completedDayKey (allows same-day wake if a brand-new campaign ID appears)
    var completedCampaignIds: Set<String>
        get() = prefs.getStringSet(KEY_COMPLETED_CAMPAIGN_IDS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_COMPLETED_CAMPAIGN_IDS, value.toSet()).apply()

    // Lightweight session flag cached for DropsWakeReceiver (avoids loading Chromium CookieManager in BroadcastReceiver)
    var hasTwitchSession: Boolean
        get() = prefs.getBoolean(KEY_HAS_TWITCH_SESSION, true)
        set(value) = prefs.edit().putBoolean(KEY_HAS_TWITCH_SESSION, value).apply()

    companion object {
        private const val PREFS_NAME = "tarkov_drops_prefs"
        private const val KEY_PREFERRED_STREAMERS = "preferred_streamers"
        private const val KEY_WIFI_ONLY = "wifi_only"
        private const val KEY_SHOW_PREVIEW = "show_preview"
        private const val KEY_LAST_NOTIFIED_CAMPAIGN = "last_notified_campaign"
        private const val KEY_TARGET_GAME = "target_game"
        private const val KEY_BSG_LINK_STATE = "bsg_link_state"
        private const val KEY_BSG_LINKED_LABEL = "bsg_linked_label"
        private const val KEY_PERM_INTRO_SHOWN = "perm_intro_shown"
        private const val KEY_LAST_AUTO_UPDATE_MS = "last_auto_update_ms"
        private const val KEY_AUTO_WAKE_ENABLED = "auto_wake_enabled"
        private const val KEY_KNOWN_CAMPAIGN_END_MS = "known_campaign_end_ms"
        private const val KEY_NEXT_AUTO_WAKE_MS = "next_auto_wake_ms"
        private const val KEY_NEXT_AUTO_WAKE_REASON = "next_auto_wake_reason"
        private const val KEY_COMPLETED_CAMPAIGN_SIG = "completed_campaign_sig"
        private const val KEY_COMPLETED_CAMPAIGN_END_MS = "completed_campaign_end_ms"
        private const val KEY_COMPLETED_DAY_KEY = "completed_day_key"
        private const val KEY_COMPLETED_CAMPAIGN_IDS = "completed_campaign_ids"
        private const val KEY_HAS_TWITCH_SESSION = "has_twitch_session"
    }
}
