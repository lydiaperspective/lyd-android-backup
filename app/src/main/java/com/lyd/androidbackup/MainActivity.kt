package com.lyd.androidbackup

import android.Manifest
import android.content.Intent
import android.provider.Settings
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun Boolean?.orFalse(): Boolean = this ?: false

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
    var pendingCsvData by remember { mutableStateOf("") }
    var appSearchQuery by remember { mutableStateOf("") }
    var pendingCategories by remember { mutableStateOf<Set<String>>(emptySet()) }
    var restorePassword by remember { mutableStateOf("") }
    var restorePasswordError by remember { mutableStateOf<String?>(null) }
    var showRestorePassword by remember { mutableStateOf(false) }
    var showRestorePreview by remember { mutableStateOf(false) }
    var archiveUri by remember { mutableStateOf<Uri?>(null) }
    var archiveInspection by remember { mutableStateOf<ArchiveInspection?>(null) }
    var contactsRestored by remember { mutableStateOf(false) }
    var callLogsRestored by remember { mutableStateOf(false) }
    var calendarRestored by remember { mutableStateOf(false) }
    var mediaRestored by remember { mutableStateOf(false) }
    var settingsRestored by remember { mutableStateOf(false) }
    var smsRestored by remember { mutableStateOf(false) }
    var documentsRestored by remember { mutableStateOf(false) }
    var restoreReportRows by remember { mutableStateOf(listOf<List<String>>()) }
    fun recordRestoreReport(category: String, result: String, detail: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        restoreReportRows = restoreReportRows + listOf(listOf(timestamp, category, result, detail))
    }
    var documentsTreeUri by remember { mutableStateOf<Uri?>(null) }
    var pendingSmsRoleRequest by remember { mutableStateOf(false) }
    var pendingSmsAction by remember { mutableStateOf("none") }
    var showSmsReturnDialog by remember { mutableStateOf(false) }
    var showSmsRoleWarning by remember { mutableStateOf(false) }
    var smsReturnLabel by remember { mutableStateOf<String?>(null) }
    var smsRoleWasTemporary by remember { mutableStateOf(SmsRoleCoordinator.isTemporaryHandoff(context)) }

    val appInventoryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri != null) {
            working = true
            status = "Saving CSV export…"
            val csv = pendingCsvData
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { writer ->
                            writer.write(csv)
                        } ?: error("Could not open the selected destination.")
                    }
                }
                working = false
                pendingCsvData = ""
                status = outcome.fold(
                    onSuccess = { "CSV export saved." },
                    onFailure = { "Could not save CSV export: ${it.message ?: "Unknown error"}" }
                )
            }
        } else {
            pendingCsvData = ""
            status = "CSV export cancelled."
        }
    }

    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null) {
            working = true
            status = "Creating backup in ${selectedDestination.title}…"
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { BackupExporter.export(context, uri, pendingCategories, backupPassword.toCharArray(), documentsTreeUri) }
                }
                working = false
                backupPassword = ""
                status = outcome.fold(
                    onSuccess = { "Backup archive created in ${selectedDestination.title}. See manifest.json for category results." },
                    onFailure = { "Backup failed: ${it.message ?: "Unknown error"}" }
                )
                if (smsRoleWasTemporary && "sms" in pendingCategories) {
                    smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context)
                    showSmsReturnDialog = true
                    pendingSmsAction = "none"
                }
            }
        } else {
            backupPassword = ""
            status = "Backup cancelled."
            if (smsRoleWasTemporary) {
                smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context)
                showSmsReturnDialog = true
                pendingSmsAction = "none"
            }
        }
    }

    val archivePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            archiveUri = uri
            restorePassword = ""
            restorePasswordError = null
            showRestorePassword = true
        }
    }

    fun verifySelectedArchive() {
        val uri = archiveUri ?: return
        if (restorePassword.length < 12) {
            restorePasswordError = "Enter the backup password (at least 12 characters)."
            return
        }
        showRestorePassword = false
        working = true
        status = "Decrypting and verifying backup…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupArchiveReader.inspect(context, uri, restorePassword.toCharArray()) }
            }
            working = false
            restorePassword = ""
            outcome.fold(
                onSuccess = {
                    archiveInspection?.deleteTemporaryFile()
                    archiveInspection = it
                    contactsRestored = false
                    callLogsRestored = false
                    calendarRestored = false
                    mediaRestored = false
                    settingsRestored = false
                    smsRestored = false
                    documentsRestored = false
                    restoreReportRows = emptyList()
                    showRestorePreview = true
                    status = "Backup authenticated and verified."
                },
                onFailure = {
                    restorePasswordError = it.message ?: "Could not verify this archive."
                    showRestorePassword = true
                    status = "Backup verification failed. Check the password or select another archive."
                }
            )
        }
    }

    fun restoreContactsNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring contacts…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupContactRestorer.restore(context, inspected.contacts, inspected.decryptedFile) }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    contactsRestored = true
                    recordRestoreReport("Contacts", "success", "Restored $it contacts; likely duplicates were skipped.")
                    status = "Restored $it contacts. Likely matches by name and phone/email were skipped; no existing contacts were deleted."
                },
                onFailure = {
                    recordRestoreReport("Contacts", "failed", it.message ?: "Unknown error")
                    status = "Contact restore failed: ${it.message ?: "Unknown error"}"
                }
            )
        }
    }

    val contactRestorePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) restoreContactsNow()
        else status = "Contacts permission was denied; no contacts were restored."
    }

    fun restoreCallLogsNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring call history…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupCallLogRestorer.restore(context, inspected.callLogs) }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    callLogsRestored = true
                    recordRestoreReport("Call history", "success", "Restored $it entries.")
                    status = "Restored $it call-log entries. Existing history was not removed; duplicates may be created."
                },
                onFailure = {
                    recordRestoreReport("Call history", "failed", it.message ?: "Unknown error")
                    status = "Call-log restore failed: ${it.message ?: "Unknown error"}"
                }
            )
        }
    }

    val callLogRestorePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) restoreCallLogsNow()
        else status = "Call-log write permission was denied; no call history was restored."
    }


    fun restoreCalendarNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring calendar events…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupCalendarRestorer.restore(context, inspected.calendarEvents) }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    calendarRestored = true
                    recordRestoreReport("Calendar", "success", "Restored $it events; matching events were skipped.")
                    status = "Restored $it calendar events. Existing events were kept; matching events were skipped."
                },
                onFailure = {
                    recordRestoreReport("Calendar", "failed", it.message ?: "Unknown error")
                    status = "Calendar restore failed: ${it.message ?: "Unknown error"}"
                }
            )
        }
    }

    val calendarRestorePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.READ_CALENDAR] == true &&
            results[Manifest.permission.WRITE_CALENDAR] == true) {
            restoreCalendarNow()
        } else {
            status = "Calendar read/write permission was denied; no events were restored."
        }
    }

    fun restoreMediaNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring photos, videos and audio…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupMediaRestorer.restore(context, inspected) }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    mediaRestored = true
                    recordRestoreReport("Photos and videos", "success", "Restored ${it.photosAndVideos} files.")
                    recordRestoreReport("Audio", "success", "Restored ${it.audio} files.")
                    status = "Restored ${it.photosAndVideos} photos/videos and ${it.audio} audio files."
                },
                onFailure = {
                    recordRestoreReport("Media", "failed_or_partial", it.message ?: "Unknown error; earlier files may already have been restored.")
                    status = "Media restore stopped: ${it.message ?: "Unknown error"}. Items already restored remain in your library."
                }
            )
        }
    }

    fun finishSmsMaintenance() {
        if (smsRoleWasTemporary && SmsRoleCoordinator.isDefaultSmsApp(context)) {
            smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context)
            showSmsReturnDialog = true
        }
        pendingSmsAction = "none"
    }

    fun restoreSmsNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring SMS text messages…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val smsCount = BackupSmsRestorer.restore(context, inspected.sms)
                    val mmsCount = BackupMmsRestorer.restore(context, inspected.mms, inspected.decryptedFile)
                    val pendingMmsCount = BackupPendingMmsRestorer.restore(context, inspected.pendingMms, inspected.decryptedFile)
                    Triple(smsCount, mmsCount, pendingMmsCount)
                }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    smsRestored = true
                    recordRestoreReport("SMS", "success", "Restored ${it.first} messages.")
                    recordRestoreReport("MMS", "success", "Restored ${it.second} messages; preserved ${it.third} payloads privately.")
                    status = "Restored ${it.first} SMS text messages, ${it.second} MMS messages and preserved ${it.third} incoming MMS payloads privately. RCS is not included."
                },
                onFailure = {
                    recordRestoreReport("SMS/MMS", "failed_or_partial", it.message ?: "Unknown error; earlier inserts may have completed.")
                    status = "SMS restore failed: ${it.message ?: "Unknown error"}"
                }
            )
            finishSmsMaintenance()
        }
    }
    fun restoreSettingsNow() {
        val inspected = archiveInspection ?: return
        working = true
        status = "Restoring selected system settings…"
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { BackupSettingsRestorer.restore(context, inspected.settings) }
            }
            working = false
            outcome.fold(
                onSuccess = {
                    settingsRestored = true
                    recordRestoreReport("System settings", "success", "Restored $it settings.")
                    status = "Restored $it system settings."
                },
                onFailure = {
                    recordRestoreReport("System settings", "failed_or_partial", it.message ?: "Unknown error; earlier settings may have changed.")
                    status = "Settings restore failed: ${it.message ?: "Unknown error"}"
                }
            )
        }
    }

    val settingsPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.System.canWrite(context)) restoreSettingsNow()
        else status = "System settings access was not granted."
    }

    val documentsTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            documentsTreeUri = uri
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            showPasswordDialog = true
            status = "Documents folder selected. Set a backup password to continue."
        } else { status = "Documents folder selection cancelled." }
    }

    val restoreDocumentsTreeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            val inspected = archiveInspection
            if (inspected != null) {
                working = true
                status = "Restoring documents into the selected folder…"
                scope.launch {
                    val outcome = withContext(Dispatchers.IO) {
                        runCatching { BackupDocumentRestorer.restore(context, inspected.documents, inspected.decryptedFile, uri) }
                    }
                    working = false
                    outcome.fold(
                        onSuccess = { count -> documentsRestored = true; recordRestoreReport("Documents", "success", "Restored $count documents."); status = "Restored " + count + " documents. Existing files were kept; conflicting names received a restored suffix." },
                        onFailure = { error -> recordRestoreReport("Documents", "failed_or_partial", error.message ?: "Unknown error; earlier files may have been restored."); status = "Document restore stopped: " + (error.message ?: "Unknown error") + ". Files already restored remain in the selected folder." }
                    )
                }
            }
        } else { status = "Document restore cancelled." }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            status = "Some permissions were denied. Those categories will be marked as unavailable; the other selected categories can still be backed up."
        }
        if ("documents" in pendingCategories) documentsTreeLauncher.launch(null)
        else showPasswordDialog = true
    }

    fun requestDestinationPermissions() {
        if (working) return
        pendingCategories = enabled.filterValues { it }.keys
        if ("documents" in pendingCategories) documentsTreeUri = null
        val required = buildList {
            if ("contacts" in pendingCategories) add(Manifest.permission.READ_CONTACTS)
            if ("call_logs" in pendingCategories) add(Manifest.permission.READ_CALL_LOG)
            if ("calendar" in pendingCategories) add(Manifest.permission.READ_CALENDAR)
            if ("sms" in pendingCategories) {
                add(Manifest.permission.READ_SMS)
                if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            }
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
            if ("bluetooth" in pendingCategories && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        val missing = required.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (missing.isEmpty()) {
            if ("documents" in pendingCategories) documentsTreeLauncher.launch(null)
            else showPasswordDialog = true
        } else {
            permissionLauncher.launch(missing)
        }
    }

    val smsRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        pendingSmsRoleRequest = SmsRoleCoordinator.isDefaultSmsApp(context)
        if (!pendingSmsRoleRequest) {
            SmsRoleCoordinator.clearPreviousDefault(context)
            pendingSmsAction = "none"
            status = "Android did not make Lyd the default SMS app. SMS backup or restore was not started."
        } else {
            smsRoleWasTemporary = SmsRoleCoordinator.isTemporaryHandoff(context)
            status = "Lyd is temporarily the default SMS app. Continuing the backup setup."
        }
    }

    fun requestDestination() {
        if (working) return
        pendingCategories = enabled.filterValues { it }.keys
        if ("sms" in pendingCategories && !SmsRoleCoordinator.isDefaultSmsApp(context)) {
            if (!SmsRoleCoordinator.isRoleAvailable(context)) {
                status = "This device does not offer the Android default SMS role."
                return
            }
            pendingSmsAction = "backup"
            showSmsRoleWarning = true
        } else {
            requestDestinationPermissions()
        }
    }

    fun requestSmsRestore() {
        if (SmsRoleCoordinator.isDefaultSmsApp(context)) {
            restoreSmsNow()
            return
        }
        if (!SmsRoleCoordinator.isRoleAvailable(context)) {
            status = "This device does not offer the Android default SMS role."
            return
        }
        pendingSmsAction = "restore"
        showSmsRoleWarning = true
    }

    val smsReturnSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (!SmsRoleCoordinator.isDefaultSmsApp(context)) {
            SmsRoleCoordinator.clearPreviousDefault(context)
            smsRoleWasTemporary = false
            showSmsReturnDialog = false
            status = "Default SMS app changed back from Lyd."
        } else {
            status = if (smsReturnLabel != null) "Lyd is still the default SMS app. Choose $smsReturnLabel in Android Default apps settings." else "Lyd is still the default SMS app. Choose your preferred messaging app in Android Default apps settings."
        }
    }
    LaunchedEffect(Unit) {
        if (smsRoleWasTemporary && SmsRoleCoordinator.isDefaultSmsApp(context)) {
            smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context)
            showSmsReturnDialog = true
        } else if (SmsRoleCoordinator.isTemporaryHandoff(context) && !SmsRoleCoordinator.isDefaultSmsApp(context)) {
            SmsRoleCoordinator.clearPreviousDefault(context)
        }
    }
    LaunchedEffect(pendingSmsRoleRequest) {
        if (pendingSmsRoleRequest) {
            pendingSmsRoleRequest = false
            if (pendingSmsAction == "restore") restoreSmsNow()
            else requestDestinationPermissions()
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
                    if (smsRoleWasTemporary && SmsRoleCoordinator.isDefaultSmsApp(context)) {
                        TextButton(onClick = {
                            smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context)
                            showSmsReturnDialog = true
                        }) { Text("Return to previous messaging app") }
                    }
                    Button(
                        onClick = { requestDestination() },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = enabled.values.any { it } && !working
                    ) {
                        Icon(Icons.Rounded.Backup, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (working) "Working…" else "Create backup")
                    }
                    OutlinedButton(
                        onClick = { archivePicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !working
                    ) {
                        Text("Verify / restore existing backup")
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
                    Text("RCS messages and other apps' private data are not available through general public APIs. SMS text backup/restore temporarily requires the default SMS role; Android asks for approval and requires you to select your previous app again afterward. Incoming raw MMS payloads are preserved privately but are not decoded into the messaging inbox. RCS is unavailable through public APIs. Documents are selected through Android's folder picker. Encrypted backup verification, contacts, call logs, media, documents and selected system settings restore are supported.",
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

    if (showRestorePassword) {
        AlertDialog(
            onDismissRequest = { showRestorePassword = false; restorePassword = ""; restorePasswordError = null },
            title = { Text("Unlock backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Enter the password used when this Lyd backup was created. The archive is verified before any restore action is offered.")
                    OutlinedTextField(
                        value = restorePassword,
                        onValueChange = { restorePassword = it; restorePasswordError = null },
                        label = { Text("Backup password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        isError = restorePasswordError != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (restorePasswordError != null) {
                        Text(restorePasswordError!!, color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { verifySelectedArchive() }) { Text("Verify archive") }
            },
            dismissButton = {
                TextButton(onClick = { showRestorePassword = false; restorePassword = ""; restorePasswordError = null }) { Text("Cancel") }
            }
        )
    }

    if (showRestorePreview && archiveInspection != null) {
        val inspected = archiveInspection!!
        val categories = inspected.manifest.optJSONObject("categories")
        val createdAt = inspected.manifest.optLong("created_at_epoch_ms", 0L)
        val formattedCreatedAt = if (createdAt > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date(createdAt))
        } else {
            "Unknown"
        }
        val sourceDevice = inspected.manifest.optJSONObject("device") ?: JSONObject()
        val sourceDeviceLabel = listOf(
            sourceDevice.optString("manufacturer").takeUnless { it.isNullOrBlank() || it == "null" },
            sourceDevice.optString("model").takeUnless { it.isNullOrBlank() || it == "null" }
        ).filterNotNull().joinToString(" ").ifBlank { "Unknown device" }
        val sourceAndroid = sourceDevice.optString("android_release").takeUnless { it.isNullOrBlank() || it == "null" }
            ?: "Unknown"
        AlertDialog(
            onDismissRequest = {
                if (!working) {
                    showRestorePreview = false
                    inspected.deleteTemporaryFile()
                    archiveInspection = null
                }
            },
            title = { Text("Backup verified") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("The password and archive authentication tag are valid. The manifest and available data indexes were read successfully.")
                    Text("Created: $formattedCreatedAt")
                    Text("Source device: $sourceDeviceLabel")
                    Text("Source Android version: $sourceAndroid")
                    TextButton(
                        enabled = !working,
                        onClick = {
                            val device = inspected.manifest.optJSONObject("device") ?: JSONObject()
                            val categoryReport = inspected.manifest.optJSONObject("categories") ?: JSONObject()
                            val rows = buildString {
                                appendLine("Backup created (epoch ms),Manufacturer,Model,Android release,SDK,Category,Status,Records,Detail")
                                val created = inspected.manifest.optLong("created_at_epoch_ms").toString()
                                if (categoryReport.length() == 0) {
                                    val fields = listOf(created, device.optString("manufacturer"), device.optString("model"),
                                        device.optString("android_release"), device.optInt("sdk_int").toString(),
                                        "none", "no_category_results", "0", "The manifest contains no category results.")
                                    appendLine(fields.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" })
                                } else {
                                    for (index in 0 until categoryReport.length()) {
                                        val category = categoryReport.names()?.optString(index) ?: continue
                                        val result = categoryReport.optJSONObject(category) ?: JSONObject()
                                        val fields = listOf(
                                            created,
                                            device.optString("manufacturer"),
                                            device.optString("model"),
                                            device.optString("android_release"),
                                            device.optInt("sdk_int").toString(),
                                            category,
                                            result.optString("status", "unknown"),
                                            if (result.has("records")) result.optInt("records").toString() else "",
                                            result.optString("detail").takeUnless { it == "null" }.orEmpty()
                                        )
                                        appendLine(fields.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" })
                                    }
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-backup-report.csv")
                        }
                    ) { Text("Export backup report (CSV)") }
                    TextButton(
                        enabled = restoreReportRows.isNotEmpty() && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Timestamp,Category,Result,Details")
                                for (row in restoreReportRows) {
                                    appendLine(row.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-restore-report.csv")
                        }
                    ) { Text("Export restore session report (CSV) · " + restoreReportRows.size + " entries") }
                    Text("Contacts: ${inspected.contacts.length()}")
                    Text("Call log entries: ${inspected.callLogs.length()}")
                    Text("Calendar events: ${inspected.calendarEvents.length()} (includes available attendees and reminders)")
                    val userAppCount = (0 until inspected.apps.length()).count { !inspected.apps.optJSONObject(it)?.optBoolean("system_app", false).orFalse() }
                    val systemAppCount = inspected.apps.length() - userAppCount
                    Text("Installed apps: $userAppCount user apps, $systemAppCount system apps")
                    OutlinedTextField(
                        value = appSearchQuery,
                        onValueChange = { appSearchQuery = it },
                        label = { Text("Find an installed app") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val matchingApps = remember(inspected.apps, appSearchQuery) {
                        (0 until inspected.apps.length()).mapNotNull { index ->
                            inspected.apps.optJSONObject(index)
                        }.filter { app ->
                            val query = appSearchQuery.trim()
                            query.isBlank() ||
                                app.optString("label").contains(query, ignoreCase = true) ||
                                app.optString("package_name").contains(query, ignoreCase = true)
                        }.take(30)
                    }
                    matchingApps.forEach { app ->
                        Text(
                            "${app.optString("label")} · ${app.optString("version_name")}\n${app.optString("package_name")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (matchingApps.isEmpty()) {
                        Text("No matching apps in this archive.", style = MaterialTheme.typography.bodySmall)
                    } else if (matchingApps.size == 30) {
                        Text("Showing up to 30 matches. Export the CSV for the full inventory.", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("App inventory is a reinstall reference only; Android does not allow this app to silently reinstall other apps or restore their private data.")
                    Text("SMS text messages: ${inspected.sms.length()}")
                    Text("MMS messages: ${inspected.mms.length()}")
                    Text("Retained incoming MMS payloads: ${inspected.pendingMms.length()} (restored privately; not shown in the messaging inbox)")
                    Text("RCS messages are not accessible through the general Android backup APIs.")
                    Text("Photos/videos: ${inspected.mediaCounts["photos"] ?: 0}")
                    Text("Audio files: ${inspected.mediaCounts["audio"] ?: 0}")
                    TextButton(
                        enabled = inspected.mediaPhotos.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Display name,MIME type,Size bytes,Date added epoch seconds,MediaStore relative path,Archive path")
                                for (index in 0 until inspected.mediaPhotos.length()) {
                                    val item = inspected.mediaPhotos.optJSONObject(index) ?: continue
                                    val fields = listOf(
                                        item.optString("display_name").takeUnless { it == "null" }.orEmpty(),
                                        item.optString("mime_type").takeUnless { it == "null" }.orEmpty(),
                                        item.optLong("size_bytes").toString(),
                                        item.optLong("date_added_epoch_seconds").toString(),
                                        item.optString("relative_path").takeUnless { it == "null" }.orEmpty(),
                                        item.optString("archive_path").takeUnless { it == "null" }.orEmpty()
                                    )
                                    appendLine(fields.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-photos-videos-index.csv")
                        }
                    ) { Text("Export photos/videos index (CSV)") }
                    TextButton(
                        enabled = inspected.mediaAudio.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Display name,MIME type,Size bytes,Date added epoch seconds,MediaStore relative path,Archive path")
                                for (index in 0 until inspected.mediaAudio.length()) {
                                    val item = inspected.mediaAudio.optJSONObject(index) ?: continue
                                    val fields = listOf(
                                        item.optString("display_name").takeUnless { it == "null" }.orEmpty(),
                                        item.optString("mime_type").takeUnless { it == "null" }.orEmpty(),
                                        item.optLong("size_bytes").toString(),
                                        item.optLong("date_added_epoch_seconds").toString(),
                                        item.optString("relative_path").takeUnless { it == "null" }.orEmpty(),
                                        item.optString("archive_path").takeUnless { it == "null" }.orEmpty()
                                    )
                                    appendLine(fields.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-audio-index.csv")
                        }
                    ) { Text("Export audio index (CSV)") }
                    Text("Documents and downloads: ${inspected.documents.length()}")

                    Text("Paired Bluetooth devices: ${inspected.bluetoothDevices.length()}")
                    TextButton(
                        enabled = inspected.bluetoothDevices.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Device name,Device address,Device type,Bond state")
                                for (index in 0 until inspected.bluetoothDevices.length()) {
                                    val device = inspected.bluetoothDevices.optJSONObject(index) ?: continue
                                    val fields = listOf(
                                        device.optString("name").takeUnless { it == "null" }.orEmpty(),
                                        device.optString("address").takeUnless { it == "null" }.orEmpty(),
                                        device.optString("device_type"),
                                        device.optInt("bond_state").toString()
                                    )
                                    appendLine(fields.joinToString(",") { value -> "\"" + value.replace("\"", "\"\"") + "\"" })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-bluetooth-pairing-reference.csv")
                        }
                    ) { Text("Export Bluetooth pairing reference (CSV)") }
                    Text("Bluetooth devices cannot be silently paired by third-party apps. Use this list to identify devices and pair them again through Android Settings.")

                    Text("Supported settings: ${inspected.settings.length()}")
                    Text("System settings restore can change display, rotation, timeout and sound preferences.")
                    Text("Media restore creates new files in Pictures/Lyd Backup, Movies/Lyd Backup and Music/Lyd Backup. Existing files are not overwritten.")
                    Text("Restore actions do not delete existing data. Matching SMS/MMS records are skipped on repeat restores; contacts and call-log entries may still be duplicated.")
                    if (categories != null) {
                        Text("Category results: " + categories.keys().asSequence().joinToString { key ->
                            "$key: ${categories.optJSONObject(key)?.optString("status") ?: "unknown"}"
                        }, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(
                        enabled = inspected.apps.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("App name,Package name,Version,Version code,Installer,System app,Updated system app,Enabled,First installed,Last updated,Google Play listing")
                                for (index in 0 until inspected.apps.length()) {
                                    val app = inspected.apps.optJSONObject(index) ?: continue
                                    val fields = listOf(
                                        app.optString("label"),
                                        app.optString("package_name"),
                                        app.optString("version_name"),
                                        app.optString("version_code"),
                                        app.optString("installer_package").takeUnless { it == "null" }.orEmpty(),
                                        app.optBoolean("system_app").toString(),
                                        app.optBoolean("updated_system_app").toString(),
                                        app.optBoolean("enabled").toString(),
                                        app.optLong("first_install_time").toString(),
                                        app.optLong("last_update_time").toString(),
                                        "https://play.google.com/store/apps/details?id=" + app.optString("package_name")
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-app-reinstall-checklist.csv")
                        }
                    ) { Text("Export app reinstall checklist (CSV)") }
                    TextButton(
                        enabled = inspected.contacts.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Display name,Phone numbers,Email addresses")
                                for (index in 0 until inspected.contacts.length()) {
                                    val contact = inspected.contacts.optJSONObject(index) ?: continue
                                    val phones = contact.optJSONArray("phones") ?: JSONArray()
                                    val emails = contact.optJSONArray("emails") ?: JSONArray()
                                    val phoneValues = (0 until phones.length()).mapNotNull { phones.optJSONObject(it)?.optString("number")?.takeIf { value -> value.isNotBlank() && value != "null" } }
                                    val emailValues = (0 until emails.length()).mapNotNull { emails.optJSONObject(it)?.optString("address")?.takeIf { value -> value.isNotBlank() && value != "null" } }
                                    val fields = listOf(
                                        contact.optString("display_name").takeUnless { it == "null" }.orEmpty(),
                                        phoneValues.joinToString("; "),
                                        emailValues.joinToString("; ")
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-contacts.csv")
                        }
                    ) { Text("Export contacts (CSV)") }
                    TextButton(
                        enabled = inspected.contacts.length() > 0 && !contactsRestored && !working,
                        onClick = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                                restoreContactsNow()
                            } else {
                                contactRestorePermission.launch(Manifest.permission.WRITE_CONTACTS)
                            }
                        }
                    ) { Text(if (contactsRestored) "Contacts restored" else "Restore contacts") }
                    TextButton(
                        enabled = inspected.callLogs.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Phone number,Date,Timestamp,Duration seconds,Call type,Cached contact name")
                                for (index in 0 until inspected.callLogs.length()) {
                                    val entry = inspected.callLogs.optJSONObject(index) ?: continue
                                    val timestamp = entry.optLong("date_epoch_ms")
                                    val callType = when (entry.optInt("type")) {
                                        android.provider.CallLog.Calls.INCOMING_TYPE -> "Incoming"
                                        android.provider.CallLog.Calls.OUTGOING_TYPE -> "Outgoing"
                                        android.provider.CallLog.Calls.MISSED_TYPE -> "Missed"
                                        android.provider.CallLog.Calls.VOICEMAIL_TYPE -> "Voicemail"
                                        android.provider.CallLog.Calls.REJECTED_TYPE -> "Rejected"
                                        android.provider.CallLog.Calls.BLOCKED_TYPE -> "Blocked"
                                        else -> "Other"
                                    }
                                    val fields = listOf(
                                        entry.optString("number"),
                                        if (timestamp > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp)) else "",
                                        timestamp.toString(),
                                        entry.optLong("duration_seconds").toString(),
                                        callType,
                                        entry.optString("cached_name").takeUnless { it == "null" }.orEmpty()
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-call-history.csv")
                        }
                    ) { Text("Export call history (CSV)") }
                    TextButton(
                        enabled = inspected.callLogs.length() > 0 && !callLogsRestored && !working,
                        onClick = {
                            if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
                                restoreCallLogsNow()
                            } else {
                                callLogRestorePermission.launch(Manifest.permission.WRITE_CALL_LOG)
                            }
                        }
                    ) { Text(if (callLogsRestored) "Call history restored" else "Restore call history") }
                    TextButton(
                        enabled = inspected.calendarEvents.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Title,Start local,End local,Start timestamp,End timestamp,All day,Time zone,Location,Description,Recurrence rule,Attendees")
                                for (index in 0 until inspected.calendarEvents.length()) {
                                    val event = inspected.calendarEvents.optJSONObject(index) ?: continue
                                    val start = event.optLong("dtstart")
                                    val end = if (event.isNull("dtend")) 0L else event.optLong("dtend")
                                    val attendees = event.optJSONArray("attendees") ?: JSONArray()
                                    val attendeeEmails = (0 until attendees.length()).mapNotNull { attendees.optJSONObject(it)?.optString("email")?.takeIf { value -> value.isNotBlank() && value != "null" } }
                                    val fields = listOf(
                                        event.optString("title").takeUnless { it == "null" }.orEmpty(),
                                        if (start > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(start)) else "",
                                        if (end > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(end)) else "",
                                        start.toString(),
                                        if (end > 0L) end.toString() else "",
                                        event.optBoolean("all_day").toString(),
                                        event.optString("event_timezone").takeUnless { it == "null" }.orEmpty(),
                                        event.optString("event_location").takeUnless { it == "null" }.orEmpty(),
                                        event.optString("description").takeUnless { it == "null" }.orEmpty(),
                                        event.optString("rrule").takeUnless { it == "null" }.orEmpty(),
                                        attendeeEmails.joinToString("; ")
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-calendar-events.csv")
                        }
                    ) { Text("Export calendar (CSV)") }
                    TextButton(
                        enabled = inspected.calendarEvents.length() > 0 && !calendarRestored && !working,
                        onClick = {
                            val canReadCalendar = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
                            val canWriteCalendar = ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
                            if (canReadCalendar && canWriteCalendar) {
                                restoreCalendarNow()
                            } else {
                                calendarRestorePermission.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
                            }
                        }
                    ) { Text(if (calendarRestored) "Calendar events restored" else "Restore calendar events") }
                    TextButton(
                        enabled = inspected.mediaCounts.values.sum() > 0 && !mediaRestored && !working,
                        onClick = { restoreMediaNow() }
                    ) { Text(if (mediaRestored) "Media restored" else "Restore photos, videos & audio") }
                    TextButton(
                        enabled = inspected.sms.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Address,Date local,Timestamp,Date sent timestamp,Message type,Read,Message body")
                                for (index in 0 until inspected.sms.length()) {
                                    val message = inspected.sms.optJSONObject(index) ?: continue
                                    val timestamp = message.optLong("date_epoch_ms")
                                    val type = when (message.optInt("type")) {
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_INBOX -> "Received"
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_SENT -> "Sent"
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_DRAFT -> "Draft"
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "Outbox"
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_FAILED -> "Failed"
                                        android.provider.Telephony.Sms.MESSAGE_TYPE_QUEUED -> "Queued"
                                        else -> "Other"
                                    }
                                    val fields = listOf(
                                        message.optString("address").takeUnless { it == "null" }.orEmpty(),
                                        if (timestamp > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp)) else "",
                                        timestamp.toString(),
                                        message.optLong("date_sent_epoch_ms").toString(),
                                        type,
                                        message.optBoolean("read").toString(),
                                        message.optString("body").takeUnless { it == "null" }.orEmpty()
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-SMS-messages.csv")
                        }
                    ) { Text("Export SMS messages (CSV)") }
                    TextButton(
                        enabled = inspected.mms.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Date local,Timestamp,Date sent timestamp,Message box,Read,Subject,Content type,Size bytes,Addresses,Text parts,Attachments")
                                for (index in 0 until inspected.mms.length()) {
                                    val message = inspected.mms.optJSONObject(index) ?: continue
                                    val timestamp = message.optLong("date_epoch_seconds") * 1000L
                                    val box = when (message.optInt("message_box")) {
                                        android.provider.Telephony.Mms.MESSAGE_BOX_INBOX -> "Inbox"
                                        android.provider.Telephony.Mms.MESSAGE_BOX_SENT -> "Sent"
                                        android.provider.Telephony.Mms.MESSAGE_BOX_DRAFTS -> "Draft"
                                        android.provider.Telephony.Mms.MESSAGE_BOX_OUTBOX -> "Outbox"
                                        else -> "Other"
                                    }
                                    val addresses = message.optJSONArray("addresses") ?: JSONArray()
                                    val addressValues = (0 until addresses.length()).mapNotNull { addresses.optJSONObject(it)?.optString("address")?.takeIf { value -> value.isNotBlank() && value != "null" } }
                                    val parts = message.optJSONArray("parts") ?: JSONArray()
                                    val textParts = mutableListOf<String>()
                                    val attachments = mutableListOf<String>()
                                    for (partIndex in 0 until parts.length()) {
                                        val part = parts.optJSONObject(partIndex) ?: continue
                                        val name = part.optString("filename").takeUnless { it == "null" || it.isBlank() }
                                            ?: part.optString("name").takeUnless { it == "null" || it.isBlank() }
                                            ?: "part-${partIndex + 1}"
                                        val contentType = part.optString("content_type").takeUnless { it == "null" }.orEmpty()
                                        if (part.has("text")) textParts.add(part.optString("text"))
                                        else attachments.add("$name ($contentType)")
                                    }
                                    val fields = listOf(
                                        if (timestamp > 0L) SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timestamp)) else "",
                                        timestamp.toString(),
                                        (message.optLong("date_sent_epoch_seconds") * 1000L).toString(),
                                        box,
                                        message.optBoolean("read").toString(),
                                        message.optString("subject").takeUnless { it == "null" }.orEmpty(),
                                        message.optString("content_type").takeUnless { it == "null" }.orEmpty(),
                                        message.optLong("size_bytes").toString(),
                                        addressValues.joinToString("; "),
                                        textParts.joinToString(" | "),
                                        attachments.joinToString("; ")
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-MMS-messages.csv")
                        }
                    ) { Text("Export MMS index (CSV)") }
                    TextButton(
                        enabled = (inspected.sms.length() + inspected.mms.length() + inspected.pendingMms.length()) > 0 && !smsRestored && !working,
                        onClick = { requestSmsRestore() }
                    ) { Text(if (smsRestored) "Messaging restored" else "Restore SMS, MMS & retained payloads") }
                    TextButton(
                        enabled = inspected.documents.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Display name,Relative path,MIME type,Size bytes,Archive path")
                                for (index in 0 until inspected.documents.length()) {
                                    val file = inspected.documents.optJSONObject(index) ?: continue
                                    val fields = listOf(
                                        file.optString("display_name").takeUnless { it == "null" }.orEmpty(),
                                        file.optString("relative_path").takeUnless { it == "null" }.orEmpty(),
                                        file.optString("mime_type").takeUnless { it == "null" }.orEmpty(),
                                        file.optLong("size_bytes").toString(),
                                        file.optString("archive_path").takeUnless { it == "null" }.orEmpty()
                                    )
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-documents-index.csv")
                        }
                    ) { Text("Export documents index (CSV)") }
                    TextButton(
                        enabled = inspected.documents.length() > 0 && !documentsRestored && !working,
                        onClick = { restoreDocumentsTreeLauncher.launch(null) }
                    ) { Text(if (documentsRestored) "Documents restored" else "Restore documents to a folder…") }
                    TextButton(
                        enabled = inspected.settings.length() > 0 && !working,
                        onClick = {
                            val rows = buildString {
                                appendLine("Setting,Android setting key,Stored value")
                                for (index in 0 until inspected.settings.length()) {
                                    val setting = inspected.settings.optJSONObject(index) ?: continue
                                    val key = setting.optString("key")
                                    val label = when (key) {
                                        Settings.System.FONT_SCALE -> "Font scale"
                                        Settings.System.SCREEN_BRIGHTNESS -> "Screen brightness"
                                        Settings.System.SCREEN_BRIGHTNESS_MODE -> "Automatic brightness mode"
                                        Settings.System.SCREEN_OFF_TIMEOUT -> "Screen timeout"
                                        Settings.System.ACCELEROMETER_ROTATION -> "Auto-rotate"
                                        Settings.System.TIME_12_24 -> "12/24-hour time format"
                                        Settings.System.DATE_FORMAT -> "Date format"
                                        Settings.System.SOUND_EFFECTS_ENABLED -> "Touch sounds"
                                        Settings.System.HAPTIC_FEEDBACK_ENABLED -> "Haptic feedback"
                                        Settings.System.VIBRATE_WHEN_RINGING -> "Vibrate when ringing"
                                        else -> key
                                    }
                                    val fields = listOf(label, key, setting.optString("value").takeUnless { it == "null" }.orEmpty())
                                    appendLine(fields.joinToString(",") { value ->
                                        "\"" + value.replace("\"", "\"\"") + "\""
                                    })
                                }
                            }
                            pendingCsvData = rows
                            appInventoryLauncher.launch("Lyd-device-settings.csv")
                        }
                    ) { Text("Export device settings (CSV)") }
                    TextButton(
                        enabled = inspected.settings.length() > 0 && !settingsRestored && !working,
                        onClick = {
                            if (Settings.System.canWrite(context)) {
                                restoreSettingsNow()
                            } else {
                                settingsPermissionLauncher.launch(
                                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).setData(Uri.parse("package:${context.packageName}"))
                                )
                            }
                        }
                    ) { Text(if (settingsRestored) "Settings restored" else "Restore system settings") }
                }
            },
            dismissButton = {
                TextButton(enabled = !working, onClick = {
                    showRestorePreview = false
                    inspected.deleteTemporaryFile()
                    archiveInspection = null
                }) { Text("Close") }
            }
        )
    }

    if (showSmsRoleWarning) {
        AlertDialog(
            onDismissRequest = { showSmsRoleWarning = false; pendingSmsAction = "none" },
            title = { Text("Temporarily use Lyd for SMS") },
            text = {
                Text("Android requires Lyd to become the default SMS app before it can back up or restore text messages. SMS and existing MMS messages will be backed up/restored. Incoming SMS will be saved. Incoming MMS received while Lyd holds the role is retained privately but is not yet imported into the system MMS database. RCS is unavailable. When the operation finishes, Android Default apps settings will let you select your previous messaging app if one existed, or choose another app.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showSmsRoleWarning = false
                    SmsRoleCoordinator.rememberPreviousDefault(context)
                    val request = SmsRoleCoordinator.requestRoleIntent(context)
                    if (request == null) {
                        pendingSmsAction = "none"
                        status = "Android could not start the SMS role request."
                    } else {
                        smsRoleLauncher.launch(request)
                    }
                }) { Text("Continue") }
            },
            dismissButton = {
                TextButton(onClick = { showSmsRoleWarning = false; pendingSmsAction = "none" }) { Text("Cancel") }
            }
        )
    }
    if (showSmsReturnDialog) {
        AlertDialog(
            onDismissRequest = { showSmsReturnDialog = false },
            title = { Text("Return to your messaging app") },
            text = {
                Text(if (smsReturnLabel != null) {
                    "Lyd has finished its SMS maintenance task. Android does not let an ordinary app switch the default SMS app silently. Open Default apps and select $smsReturnLabel to return to your usual setup."
                } else {
                    "Lyd has finished its SMS maintenance task. No previous default messaging app was detected. Open Default apps and choose the messaging app you want to use."
                })
            },
            confirmButton = {
                TextButton(onClick = {
                    smsReturnSettingsLauncher.launch(SmsRoleCoordinator.defaultAppsSettingsIntent())
                }) { Text("Open Default apps") }
            },
            dismissButton = {
                TextButton(onClick = { showSmsReturnDialog = false }) { Text("Later") }
            }
        )
    }
    if (showPasswordDialog) {
        AlertDialog(
            onDismissRequest = { showPasswordDialog = false; backupPassword = ""; passwordError = null; if (smsRoleWasTemporary) { smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context); showSmsReturnDialog = true; pendingSmsAction = "none" } },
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
                TextButton(onClick = { showPasswordDialog = false; backupPassword = ""; passwordError = null; if (smsRoleWasTemporary) { smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context); showSmsReturnDialog = true; pendingSmsAction = "none" } }) { Text("Cancel") }
            }
        )
    }

    if (showDestinationPicker) {
        AlertDialog(
            onDismissRequest = { showDestinationPicker = false; if (smsRoleWasTemporary) { smsReturnLabel = SmsRoleCoordinator.previousDefaultLabel(context); showSmsReturnDialog = true; pendingSmsAction = "none" } },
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
    CategoryAvailability.REQUIRES_DEFAULT_SMS_ROLE -> "Temporarily requires default SMS role for backup/restore"
    CategoryAvailability.REQUIRES_FOLDER_SELECTION -> "Requires folder selection"
    CategoryAvailability.LIMITED -> "Limited by Android"
    CategoryAvailability.UNSUPPORTED -> "Not available through public APIs"
    CategoryAvailability.PLANNED -> "Coming in a later build"
}
