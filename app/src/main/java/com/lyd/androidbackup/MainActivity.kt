package com.lyd.androidbackup

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class BackupDestination(val title: String, val detail: String) {
    INTERNAL("Internal storage", "Save in a folder on this phone"),
    USB("USB-C storage", "Choose an attached USB drive"),
    NETWORK("Network storage (SMB/NAS)", "Choose an SMB share exposed by an Android document provider")
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { LydBackupTheme { BackupHome() } }
    }
}

@Composable
private fun LydBackupTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(), content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackupHome() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled = remember {
        mutableStateMapOf<String, Boolean>().apply {
            defaultCategories.forEach { put(it.id, it.enabledByDefault) }
        }
    }
    var showLimits by remember { mutableStateOf(false) }
    var showPasswordDialog by remember { mutableStateOf(false) }
    var showDestinationPicker by remember { mutableStateOf(false) }
    var backupPassword by remember { mutableStateOf("") }
    var passwordError by remember { mutableStateOf<String?>(null) }
    var selectedDestination by remember { mutableStateOf(BackupDestination.INTERNAL) }
    var status by remember { mutableStateOf("Choose categories, then create a backup archive.") }
    var working by remember { mutableStateOf(false) }
    var pendingCategories by remember { mutableStateOf<Set<String>>(emptySet()) }

    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            working = true
            status = "Creating backup in ${selectedDestination.title}…"
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { BackupExporter.export(context, uri, pendingCategories, backupPassword.toCharArray()) }
                }
                working = false
                backupPassword = ""
                status = outcome.fold(
                    onSuccess = { "Backup archive created in ${selectedDestination.title}. See manifest.json for category results." },
                    onFailure = { "Backup failed: ${it.message ?: "Unknown error"}" }
                )
            }
        } else {
            backupPassword = ""
            status = "Backup cancelled."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            status = "Some permissions were denied. Those categories will be marked as unavailable; the other selected categories can still be backed up."
        }
        showPasswordDialog = true
    }

    fun requestDestination() {
        if (working) return
        pendingCategories = enabled.filterValues { it }.keys
        val required = buildList {
            if ("contacts" in pendingCategories) add(Manifest.permission.READ_CONTACTS)
            if ("call_logs" in pendingCategories) add(Manifest.permission.READ_CALL_LOG)
            if ("sms" in pendingCategories) add(Manifest.permission.READ_SMS)
            if ("photos" in pendingCategories) {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    add(Manifest.permission.READ_MEDIA_IMAGES)
                    add(Manifest.permission.READ_MEDIA_VIDEO)
                    if (android.os.Build.VERSION.SDK_INT >= 34) {
                        add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    }
                } else {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
            if ("audio" in pendingCategories) {
                if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.READ_MEDIA_AUDIO)
                else add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (missing.isEmpty()) {
            showPasswordDialog = true
        } else {
            permissionLauncher.launch(missing)
        }
    }

    fun launchDestinationPicker() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        documentLauncher.launch("lyd-backup-$stamp.lydbackup")
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Lyd Android Backup")
                        Text("Device backup manager", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                actions = {
                    IconButton(onClick = { showLimits = !showLimits }) {
                        Icon(Icons.Rounded.Info, contentDescription = "Backup limitations")
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("${enabled.values.count { it }} categories selected",
                        style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(8.dp))
                    Text("Destination: ${selectedDestination.title}", style = MaterialTheme.typography.bodySmall)
                    Text(status, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { requestDestination() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled.values.any { it } && !working
                    ) {
                        Icon(Icons.Rounded.Backup, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (working) "Working…" else "Create backup")
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Choose what to back up", style = MaterialTheme.typography.titleMedium)
                        Text("Select each category independently. Choose a destination when you create the archive.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (showLimits) {
                item {
                    Text("Android restrictions", style = MaterialTheme.typography.titleMedium)
                    Text("RCS messages and other apps' private data are not available through general public APIs. SMS restoration requires the default SMS role. This build creates encrypted exports; restore is not implemented yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(defaultCategories, key = { it.id }) { category ->
                Card {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(category.title, style = MaterialTheme.typography.titleSmall)
                            Text(category.description, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(category.availability.label(), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary)
                        }
                        Switch(
                            checked = enabled[category.id] == true,
                            onCheckedChange = { enabled[category.id] = it },
                            enabled = category.availability != CategoryAvailability.UNSUPPORTED &&
                                category.availability != CategoryAvailability.PLANNED && !working
                        )
                    }
                }
            }
        }
    }

    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = { showPasswordDialog = false; backupPassword = ""; passwordError = null },
            title = { Text("Protect your backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Your archive will be encrypted with AES-256-GCM. Use a strong password and keep it somewhere safe; there is no password reset.")
                    OutlinedTextField(
                        value = backupPassword,
                        onValueChange = { backupPassword = it; passwordError = null },
                        label = { Text("Backup password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = passwordError != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (passwordError != null) {
                        Text(passwordError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("At least 12 characters. You will need this password to decrypt the archive.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (backupPassword.length < 12) passwordError = "Use at least 12 characters."
                    else { showPasswordDialog = false; showDestinationPicker = true }
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { showPasswordDialog = false; backupPassword = ""; passwordError = null }) { Text("Cancel") }
            }
        )
    }

    if (showDestinationPicker) {
        AlertDialog(
            onDismissRequest = { showDestinationPicker = false },
            title = { Text("Choose backup destination") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BackupDestination.entries.forEach { destination ->
                        OutlinedButton(
                            onClick = {
                                selectedDestination = destination
                                showDestinationPicker = false
                                launchDestinationPicker()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(destination.title)
                                Text(destination.detail, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    Text("For network backups, your file picker must provide access to the SMB/NAS location. If it does not appear, install or enable a compatible SMB document provider.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showDestinationPicker = false }) { Text("Cancel") } }
        )
    }
}

private fun CategoryAvailability.label(): String = when (this) {
    CategoryAvailability.AVAILABLE -> "Available"
    CategoryAvailability.REQUIRES_PERMISSION -> "Requires permission"
    CategoryAvailability.REQUIRES_DEFAULT_SMS_ROLE -> "Requires permission"
    CategoryAvailability.LIMITED -> "Limited by Android"
    CategoryAvailability.UNSUPPORTED -> "Not available through public APIs"
    CategoryAvailability.PLANNED -> "Coming in a later build"
}
