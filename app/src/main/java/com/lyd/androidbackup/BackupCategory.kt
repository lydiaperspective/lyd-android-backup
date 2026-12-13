package com.lyd.androidbackup

data class BackupCategory(
    val id: String,
    val title: String,
    val description: String,
    val enabledByDefault: Boolean = false,
    val availability: CategoryAvailability = CategoryAvailability.PLANNED
)

enum class CategoryAvailability {
    AVAILABLE, REQUIRES_PERMISSION, REQUIRES_DEFAULT_SMS_ROLE, REQUIRES_FOLDER_SELECTION, LIMITED, UNSUPPORTED, PLANNED
}

val defaultCategories = listOf(
    BackupCategory("contacts", "Contacts", "Names, phone numbers, email addresses", true, CategoryAvailability.REQUIRES_PERMISSION),
    BackupCategory("call_logs", "Call logs", "Call history, timestamps and durations", true, CategoryAvailability.REQUIRES_PERMISSION),
    BackupCategory("sms", "SMS messages", "SMS/MMS messages and attachments; temporarily requests the default SMS role for backup/restore", true, CategoryAvailability.REQUIRES_DEFAULT_SMS_ROLE),
    BackupCategory("rcs", "RCS messages", "Not exposed through a general public Android backup API", false, CategoryAvailability.UNSUPPORTED),
    BackupCategory("apps", "Installed applications", "User and system app inventory with versions and installer details; no APK or private app-data backup", true, CategoryAvailability.LIMITED),
    BackupCategory("calendar", "Calendar events", "Events, attendees and reminders; restores into a writable calendar", false, CategoryAvailability.REQUIRES_PERMISSION),
    BackupCategory("photos", "Photos and videos", "Images and videos accessible through Android media permissions", false, CategoryAvailability.REQUIRES_PERMISSION),
    BackupCategory("documents", "Documents and downloads", "Back up files and subfolders from a folder you choose; restore into a folder you choose", false, CategoryAvailability.REQUIRES_FOLDER_SELECTION),
    BackupCategory("audio", "Music and audio", "Audio files accessible through Android media permissions", false, CategoryAvailability.REQUIRES_PERMISSION),
    BackupCategory("settings", "Device settings", "Only settings exposed through public APIs", false, CategoryAvailability.LIMITED),
    BackupCategory("bluetooth", "Paired Bluetooth devices", "Device names and pairing details for reference; re-pairing must be completed in Android Settings", false, CategoryAvailability.REQUIRES_PERMISSION)
)
