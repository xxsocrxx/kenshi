package com.kenshi.multimanager.model

data class SavedAccount(
    val id: String,
    val robloxUserId: Long = 0L,
    val username: String = "",
    val displayName: String = "",
    val cookie: String,
    val customGameLink: String = "",
    val customGameName: String = "",
    val status: String = "Saved", // "Valid", "Saved", "Signed out"
    val lastCheckedMs: Long = 0L
)
