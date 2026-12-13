package com.lyd.androidbackup

import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.provider.Telephony

object SmsRoleCoordinator {
    private const val PREFS = "sms_role_handoff"
    private const val PREVIOUS_PACKAGE = "previous_default_package"
    private const val TEMPORARY_HANDOFF = "temporary_handoff"

    fun isDefaultSmsApp(context: Context): Boolean =
        Telephony.Sms.getDefaultSmsPackage(context) == context.packageName

    fun isRoleAvailable(context: Context): Boolean {
        val manager = context.getSystemService(RoleManager::class.java) ?: return false
        return manager.isRoleAvailable(RoleManager.ROLE_SMS)
    }

    fun requestRoleIntent(context: Context): Intent? {
        val manager = context.getSystemService(RoleManager::class.java) ?: return null
        if (!manager.isRoleAvailable(RoleManager.ROLE_SMS)) return null
        return manager.createRequestRoleIntent(RoleManager.ROLE_SMS)
    }

    fun rememberPreviousDefault(context: Context) {
        val current = Telephony.Sms.getDefaultSmsPackage(context)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (!current.isNullOrBlank() && current != context.packageName) {
                putString(PREVIOUS_PACKAGE, current)
            } else {
                remove(PREVIOUS_PACKAGE)
            }
            putBoolean(TEMPORARY_HANDOFF, true)
        }
    }

    fun isTemporaryHandoff(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(TEMPORARY_HANDOFF, false)

    fun previousDefaultPackage(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREVIOUS_PACKAGE, null)
            ?.takeIf { it.isNotBlank() && it != context.packageName }

    fun previousDefaultLabel(context: Context): String? {
        val packageName = previousDefaultPackage(context) ?: return null
        return runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getApplicationInfo(packageName, 0).let {
                context.packageManager.getApplicationLabel(it).toString()
            }
        }.getOrNull()
    }

    fun defaultAppsSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)

    fun clearPreviousDefault(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(PREVIOUS_PACKAGE).remove(TEMPORARY_HANDOFF).apply()
    }
}
