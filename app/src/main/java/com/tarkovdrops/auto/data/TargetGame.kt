package com.tarkovdrops.auto.data

enum class TargetGame(
    val prefValue: String,
    val jsMode: String,
    val displayName: String,
    val shortBadge: String
) {
    BOTH("both", "both", "타르코프 본편 + 아레나", "본편+아레나"),
    EFT_ONLY("eft", "eft", "타르코프 본편 전용", "본편"),
    ARENA_ONLY("arena", "arena", "타르코프 아레나 전용", "아레나");

    companion object {
        fun fromPref(value: String?): TargetGame =
            entries.firstOrNull { it.prefValue == value } ?: BOTH
    }
}
