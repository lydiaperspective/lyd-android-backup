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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    var status by remember { mutableStateOf("Choose categories, then create a backup archive.") }
    var working by remember { mutableStateOf(false) }
    var pendingCategories by remember { mutableStateOf<Set<String>>(emptySet()) }

    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            working = true
            status = "Creating backup…"
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { BackupExporter.export(context, uri, pendingCategories) }
                }
                working = false
                status = outcome.fold(
                    onSuccess = { "Backup archive created. Check the category results in manifest.json." },
                    onFailure = { "Backup failed: ${it.message ?: "Unknown error"}" }
                )
            }
        } else {
            status = "Backup cancelled."
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        documentLauncher.launch("lyd-backup-$stamp.lydbackup")
    }

    fun beginBackup() {
        if (working) return
        pendingCategories = enabled.filterValues { it }.keys
        val required = buildList {
            if ("contacts" in pendingCategories) add(Manifest.permission.READ_CONTACTS)
            if ("call_logs" in pendingCategories) add(Manifest.permission.READ_CALL_LOG)
            if ("sms" in pendingCategories) add(Manifest.permission.READ_SMS)
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (missing.isEmpty()) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            documentLauncher.launch("lyd-backup-$stamp.lydbackup")
        } else {
            permissionLauncher.launch(missing)
        }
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
                    Text(status, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { beginBackup() },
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
                        Text("Select each category independently. The archive is saved to a location you choose. Categories that Android blocks or that are not implemented are clearly identified.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (showLimits) {
                item {
                    Text("Android restrictions", style = MaterialTheme.typography.titleMedium)
                    Text("RCS messages and other apps' private data are not available through general public APIs. SMS restoration requires the default SMS role. This first backup implementation exports data; restore support is a separate development stage.",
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
}

private fun CategoryAvailability.label(): String = when (this) {
    CategoryAvailability.AVAILABLE -> "Available"
    CategoryAvailability.REQUIRES_PERMISSION -> "Requires permission"
    CategoryAvailability.REQUIRES_DEFAULT_SMS_ROLE -> "Requires permission"
    CategoryAvailability.LIMITED -> "Limited by Android"
    CategoryAvailability.UNSUPPORTED -> "Not available through public APIs"
    CategoryAvailability.PLANNED -> "Coming in a later build"
}
