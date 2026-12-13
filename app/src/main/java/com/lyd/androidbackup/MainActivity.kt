package com.lyd.androidbackup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.unit.dp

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
    val enabled = remember {
        mutableStateMapOf<String, Boolean>().apply {
            defaultCategories.forEach { put(it.id, it.enabledByDefault) }
        }
    }
    var showLimits by remember { mutableStateOf(false) }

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
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = { /* Backup pipeline is added in the next implementation stage. */ },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled.values.any { it }
                    ) {
                        Icon(Icons.Rounded.Backup, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Create backup")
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
                        Text("Each category can be selected independently. Android permissions and system roles determine what can actually be exported or restored.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (showLimits) {
                item {
                    Text("Android restrictions", style = MaterialTheme.typography.titleMedium)
                    Text("RCS content and other apps' private data are not available to ordinary third-party apps. SMS restoration requires the default SMS role. Some permissions are restricted by Android and app-store policy.",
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
                            enabled = category.availability != CategoryAvailability.UNSUPPORTED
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
    CategoryAvailability.REQUIRES_DEFAULT_SMS_ROLE -> "Requires default SMS role"
    CategoryAvailability.LIMITED -> "Limited by Android"
    CategoryAvailability.UNSUPPORTED -> "Not available through public APIs"
    CategoryAvailability.PLANNED -> "Planned"
}
