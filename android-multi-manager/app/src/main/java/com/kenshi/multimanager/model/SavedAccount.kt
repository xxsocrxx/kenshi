package com.kenshi.multimanager.model

data class SavedAccount(
    val id: String,
    val robloxUserId: Long = 0L,
    val username: String = "",
    val displayName: String = "",
    val cookie: String,
    val avatarUrl: String = "",
    val customGameLink: String = "",
    val customGameName: String = "",
    val status: String = "Saved", // "Valid", "Saved", "Signed out", "Check failed"
    val presenceText: String = "",
    val presencePlaceId: String = "",
    val lastCheckedMs: Long = 0L
)
