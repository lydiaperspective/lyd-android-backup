package com.lyd.androidbackup

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Telephony
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class ArchiveInspection(
    val decryptedFile: File,
    val manifest: JSONObject,
    val contacts: JSONArray,
    val callLogs: JSONArray,
    val calendarEvents: JSONArray,
    val apps: JSONArray,
    val sms: JSONArray,
    val mms: JSONArray,
    val pendingMms: JSONArray,
    val documents: JSONArray,
    val settings: JSONArray,
    val bluetoothDevices: JSONArray,
    val mediaPhotos: JSONArray,
    val mediaAudio: JSONArray,
    val mediaCounts: Map<String, Int>
) {
    fun deleteTemporaryFile() {
        decryptedFile.delete()
    }
}

/**
 * Decrypts to a private cache file first. AES-GCM authentication must finish
 * successfully before any archive contents are exposed to the restore UI.
 */
object BackupArchiveReader {
    private val magic = "LYDBKUP1".toByteArray(Charsets.US_ASCII)
    private const val MAX_ARCHIVE_BYTES = 1_073_741_824L
    private const val MAX_JSON_BYTES = 32L * 1024 * 1024

    fun inspect(context: Context, source: Uri, password: CharArray): ArchiveInspection {
        require(password.size >= 12) { "Enter the password used when this backup was created." }
        val decrypted = File.createTempFile("lyd-verified-", ".zip", context.cacheDir)
        try {
            context.contentResolver.openInputStream(source)?.use { input ->
                val header = ByteArray(8)
                readFully(input, header)
                if (!header.contentEquals(magic)) throw IOException("This is not a supported Lyd backup archive.")
                val salt = ByteArray(16).also { readFully(input, it) }
                val nonce = ByteArray(12).also { readFully(input, it) }
                val keySpec = PBEKeySpec(password, salt, 210_000, 256)
                val key = try {
                    SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
                } finally {
                    keySpec.clearPassword()
                    password.fill('\u0000')
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                }
                key.fill(0)
                CipherInputStream(input, cipher).use { decryptedInput ->
                    FileInputStreamHolder.copyBounded(decryptedInput, decrypted, MAX_ARCHIVE_BYTES)
                }
            } ?: throw IOException("Could not open the selected backup file.")

            ZipFile(decrypted).use { zip ->
                validateArchiveEntries(zip)
                val manifestEntry = zip.getEntry("manifest.json")
                    ?: throw IOException("The archive is missing manifest.json.")
                val manifest = JSONObject(readUtf8Bounded(zip, manifestEntry, "manifest.json"))
                if (manifest.optString("format") != "lydbackup" || manifest.optInt("format_version") != 1) {
                    throw IOException("This backup format version is not supported.")
                }
                val contacts = readArray(zip, "contacts.json")
                val callLogs = readArray(zip, "call-logs.json")
                val calendarEvents = readArray(zip, "calendar-events.json")
                val apps = readArray(zip, "installed-apps.json")
                val sms = readArray(zip, "sms.json")
                val mms = readArray(zip, "mms.json")
                val pendingMms = readArray(zip, "pending-mms.json")
                val documents = readArray(zip, "documents-index.json")
                val settings = readArray(zip, "device-settings.json")
                val bluetoothDevices = readArray(zip, "bluetooth-devices.json")
                val mediaPhotos = readArray(zip, "photos-index.json")
                val mediaAudio = readArray(zip, "audio-index.json")
                val media = mapOf("photos" to mediaPhotos.length(), "audio" to mediaAudio.length())
                return ArchiveInspection(decrypted, manifest, contacts, callLogs, calendarEvents, apps, sms, mms, pendingMms, documents, settings, bluetoothDevices, mediaPhotos, mediaAudio, media)
            }
        } catch (error: Exception) {
            decrypted.delete()
            var cause: Throwable? = error
            var authenticationFailure = false
            while (cause != null) {
                if (cause is javax.crypto.AEADBadTagException) authenticationFailure = true
                cause = cause.cause
            }
            if (authenticationFailure) {
                throw IOException("The password is incorrect or the archive has been modified.")
            }
            throw error
        } finally {
            password.fill('\u0000')
        }
    }

    /**
     * Reject ambiguous or unsafe ZIP layouts before any restore screen can use
     * the archive. Authentication does not replace structural validation.
     */
    private fun validateArchiveEntries(zip: ZipFile) {
        val seen = HashSet<String>()
        val entries = zip.entries()
        var count = 0
        var declaredTotal = 0L
        var actualTotal = 0L
        val maxEntries = 200_000
        val maxDeclaredTotal = 10L * 1024 * 1024 * 1024

        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            count++
            if (count > maxEntries) throw IOException("The backup contains too many archive entries.")
            val name = entry.name
            if (name.isBlank() || name.startsWith("/") || name.startsWith("\\") ||
                name.contains("\\") || name.contains(":") ||
                name.split('/').any { it == ".." || it == "." }) {
                throw IOException("The backup contains an unsafe archive path.")
            }
            if (!seen.add(name)) throw IOException("The backup contains duplicate archive paths.")
            if (entry.size >= 0) {
                if (entry.size > MAX_ARCHIVE_BYTES) throw IOException("An archive entry exceeds the 1 GB safety limit.")
                declaredTotal += entry.size
                if (declaredTotal > maxDeclaredTotal) {
                    throw IOException("The backup's declared uncompressed size exceeds the 10 GB safety limit.")
                }
            }
            if (!entry.isDirectory) {
                var actualEntryBytes = 0L
                zip.getInputStream(entry).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        actualEntryBytes += read
                        actualTotal += read
                        if (actualEntryBytes > MAX_ARCHIVE_BYTES) {
                            throw IOException("An archive entry exceeds the 1 GB safety limit.")
                        }
                        if (actualTotal > maxDeclaredTotal) {
                            throw IOException("The backup's actual uncompressed size exceeds the 10 GB safety limit.")
                        }
                    }
                }
                if (entry.size >= 0 && actualEntryBytes != entry.size) {
                    throw IOException("An archive entry has an inconsistent uncompressed size.")
                }
            }
        }
    }

    private fun readArray(zip: ZipFile, name: String): JSONArray {
        val entry = zip.getEntry(name) ?: return JSONArray()
        if (entry.size > MAX_JSON_BYTES) throw IOException("$name exceeds the safe size limit.")
        return JSONArray(readUtf8Bounded(zip, entry, name))
    }

    private fun readUtf8Bounded(zip: ZipFile, entry: java.util.zip.ZipEntry, name: String): String {
        if (entry.size > MAX_JSON_BYTES) throw IOException("$name exceeds the safe size limit.")
        val output = java.io.ByteArrayOutputStream()
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > MAX_JSON_BYTES) throw IOException("$name exceeds the safe size limit.")
                output.write(buffer, 0, count)
            }
        }
        return output.toString(Charsets.UTF_8.name())
    }

    private fun readFully(input: java.io.InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw IOException("The backup file is incomplete.")
            offset += count
        }
    }

    private object FileInputStreamHolder {
        fun copyBounded(input: java.io.InputStream, destination: File, maxBytes: Long) {
            destination.outputStream().buffered().use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) throw IOException("The decrypted archive exceeds the 1 GB safety limit.")
                    output.write(buffer, 0, count)
                }
            }
        }
    }
}

object BackupContactRestorer {
    fun restore(context: Context, contacts: JSONArray, archive: File): Int {
        val resolver = context.contentResolver
        var restored = 0
        for (index in 0 until contacts.length()) {
            val contact = contacts.optJSONObject(index) ?: continue
            if (isLikelyDuplicate(context, contact)) continue
            val operations = ArrayList<ContentProviderOperation>()
            val dataRows = contact.optJSONArray("data_rows") ?: JSONArray()
            val hasStructuredName = (0 until dataRows.length()).any { rowIndex ->
                dataRows.optJSONObject(rowIndex)?.optString("mime_type") ==
                    ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
            }
            val rawContactIndex = operations.size
            operations += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build()

            val displayName = contact.optString("display_name").takeIf { it.isNotBlank() && it != "null" }
            if (displayName != null && !hasStructuredName) {
                operations += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactIndex)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, displayName)
                    .build()
            }
            val phones = contact.optJSONArray("phones") ?: JSONArray()
            for (i in 0 until phones.length()) {
                val phone = phones.optJSONObject(i) ?: continue
                val number = phone.optString("number").takeIf { it.isNotBlank() && it != "null" } ?: continue
                operations += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactIndex)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, phone.optInt("type", ContactsContract.CommonDataKinds.Phone.TYPE_OTHER))
                    .build()
            }
            val emails = contact.optJSONArray("emails") ?: JSONArray()
            for (i in 0 until emails.length()) {
                val email = emails.optJSONObject(i) ?: continue
                val address = email.optString("address").takeIf { it.isNotBlank() && it != "null" } ?: continue
                operations += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactIndex)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, address)
                    .withValue(ContactsContract.CommonDataKinds.Email.TYPE, email.optInt("type", ContactsContract.CommonDataKinds.Email.TYPE_OTHER))
                    .build()
            }
            val supportedMimeTypes = setOf(
                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Relation.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.SipAddress.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Im.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
            )
            val dataColumns = arrayOf(
                ContactsContract.Data.DATA1, ContactsContract.Data.DATA2,
                ContactsContract.Data.DATA3, ContactsContract.Data.DATA4,
                ContactsContract.Data.DATA5, ContactsContract.Data.DATA6,
                ContactsContract.Data.DATA7, ContactsContract.Data.DATA8,
                ContactsContract.Data.DATA9, ContactsContract.Data.DATA10,
                ContactsContract.Data.DATA11, ContactsContract.Data.DATA12,
                ContactsContract.Data.DATA13, ContactsContract.Data.DATA14
            )
            for (rowIndex in 0 until dataRows.length()) {
                val row = dataRows.optJSONObject(rowIndex) ?: continue
                val mime = row.optString("mime_type")
                if (mime !in supportedMimeTypes) continue
                val values = row.optJSONObject("values") ?: JSONObject()
                val operation = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactIndex)
                    .withValue(ContactsContract.Data.MIMETYPE, mime)
                for (columnIndex in dataColumns.indices) {
                    val key = "data${columnIndex + 1}"
                    if (values.has(key) && !values.isNull(key)) {
                        operation.withValue(dataColumns[columnIndex], values.optString(key))
                    }
                }
                operations += operation.build()
            }

            val photoPath = contact.optString("photo_archive_path")
            if (photoPath.startsWith("contacts/photos/") && !photoPath.contains("..") && !photoPath.startsWith("/")) {
                val photoBytes = readContactPhoto(archive, photoPath)
                if (photoBytes != null) {
                    operations += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawContactIndex)
                        .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE)
                        .withValue(ContactsContract.CommonDataKinds.Photo.PHOTO, photoBytes)
                        .build()
                }
            }
            resolver.applyBatch(ContactsContract.AUTHORITY, operations)
            restored++
        }
        return restored
    }

    /**
     * Skip a contact only when the display name and at least one phone number or
     * email address match. Name-only matching is intentionally avoided.
     */
    private fun isLikelyDuplicate(context: Context, contact: JSONObject): Boolean {
        val name = contact.optString("display_name").trim()
        if (name.isBlank() || name == "null") return false
        val phones = contact.optJSONArray("phones") ?: JSONArray()
        val emails = contact.optJSONArray("emails") ?: JSONArray()
        val importedNumbers = (0 until phones.length()).mapNotNull { index ->
            phones.optJSONObject(index)?.optString("number")
                ?.filter { it.isDigit() }?.takeIf { it.isNotBlank() }
        }.toSet()
        val importedEmails = (0 until emails.length()).mapNotNull { index ->
            emails.optJSONObject(index)?.optString("address")
                ?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "null" }
        }.toSet()
        if (importedNumbers.isEmpty() && importedEmails.isEmpty()) return false

        val candidateIds = mutableListOf<String>()
        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID),
            "${ContactsContract.Contacts.DISPLAY_NAME}=? COLLATE NOCASE",
            arrayOf(name), null
        )?.use { cursor ->
            while (cursor.moveToNext()) candidateIds += cursor.getString(0)
        }
        for (candidateId in candidateIds) {
            var phoneMatch = false
            if (importedNumbers.isNotEmpty()) {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
                    "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID}=?",
                    arrayOf(candidateId), null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val existing = cursor.getString(0)?.filter { it.isDigit() }.orEmpty()
                        if (existing.isNotBlank() && existing in importedNumbers) phoneMatch = true
                    }
                }
            }
            if (phoneMatch) return true
            if (importedEmails.isNotEmpty()) {
                context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS),
                    "${ContactsContract.CommonDataKinds.Email.CONTACT_ID}=?",
                    arrayOf(candidateId), null
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val existing = cursor.getString(0)?.trim()?.lowercase().orEmpty()
                        if (existing.isNotBlank() && existing in importedEmails) return true
                    }
                }
            }
        }
        return false
    }
}

    private fun readContactPhoto(archive: File, path: String): ByteArray? {
        ZipFile(archive).use { zip ->
            val entry = zip.getEntry(path) ?: return null
            if (entry.size < 0 || entry.size > 20L * 1024 * 1024) throw IOException("A contact photo exceeds the 20 MB restore limit.")
            zip.getInputStream(entry).use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 20L * 1024 * 1024) throw IOException("A contact photo exceeds the 20 MB restore limit.")
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            }
        }
    }

object BackupCallLogRestorer {
    fun restore(context: Context, entries: JSONArray): Int {
        val resolver = context.contentResolver
        var restored = 0
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            val number = entry.optString("number").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val date = entry.optLong("date_epoch_ms", 0L)
            val duration = entry.optLong("duration_seconds", 0L).coerceAtLeast(0L)
            val type = entry.optInt("type", CallLog.Calls.MISSED_TYPE)
            if (date <= 0L || type !in CallLog.Calls.INCOMING_TYPE..CallLog.Calls.VOICEMAIL_TYPE) continue
            val duplicate = resolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls._ID),
                "${CallLog.Calls.NUMBER}=? AND ${CallLog.Calls.DATE}=? AND ${CallLog.Calls.DURATION}=? AND ${CallLog.Calls.TYPE}=?",
                arrayOf(number, date.toString(), duration.toString(), type.toString()),
                null
            )?.use { it.moveToFirst() } ?: false
            if (duplicate) continue
            val values = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                put(CallLog.Calls.DATE, date)
                put(CallLog.Calls.DURATION, duration)
                put(CallLog.Calls.TYPE, type)
                entry.optString("cached_name").takeIf { it.isNotBlank() && it != "null" }?.let {
                    put(CallLog.Calls.CACHED_NAME, it)
                }
            }
            if (resolver.insert(CallLog.Calls.CONTENT_URI, values) == null) {
                throw IllegalStateException("Android did not accept a call-log entry.")
            }
            restored++
        }
        return restored
    }
}


data class MediaRestoreResult(val photosAndVideos: Int, val audio: Int)

object BackupMediaRestorer {
    private const val MAX_MEDIA_ITEM_BYTES = 1_073_741_824L

    fun restore(context: Context, inspection: ArchiveInspection): MediaRestoreResult {
        val zip = ZipFile(inspection.decryptedFile)
        zip.use {
            val photos = restoreIndex(context, zip, "photos-index.json")
            val audio = restoreIndex(context, zip, "audio-index.json")
            return MediaRestoreResult(photos, audio)
        }
    }

    private fun restoreIndex(context: Context, zip: ZipFile, indexName: String): Int {
        val entry = zip.getEntry(indexName) ?: return 0
        if (entry.size > 32L * 1024 * 1024) throw IOException("$indexName exceeds the safe size limit.")
        val jsonBytes = java.io.ByteArrayOutputStream()
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > 32L * 1024 * 1024) throw IOException("$indexName exceeds the safe size limit.")
                jsonBytes.write(buffer, 0, count)
            }
        }
        val index = JSONArray(jsonBytes.toString(Charsets.UTF_8.name()))
        var restored = 0
        for (i in 0 until index.length()) {
            val item = index.optJSONObject(i) ?: continue
            val archivePath = item.optString("archive_path")
            if (!archivePath.startsWith("media/") || archivePath.contains("..") || archivePath.startsWith("/")) {
                continue
            }
            val isAudio = indexName == "audio-index.json"
            val isVideo = archivePath.startsWith("media/videos/")
            val isPhoto = archivePath.startsWith("media/photos/")
            if ((isAudio && !archivePath.startsWith("media/audio/")) ||
                (!isAudio && !isPhoto && !isVideo)) continue
            val source = zip.getEntry(archivePath) ?: continue
            if (source.size > MAX_MEDIA_ITEM_BYTES) throw IOException("A media item exceeds the 1 GB restore limit.")
            val collection = when {
                isAudio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val displayName = item.optString("display_name").takeIf { it.isNotBlank() && it != "null" }
                ?.filter { it.isLetterOrDigit() || it in " ._-()" } ?: "restored-media-$i"
            val mime = item.optString("mime_type").takeIf { it.isNotBlank() && it != "null" }
                ?: if (isAudio) "application/octet-stream" else if (isVideo) "video/mp4" else "image/jpeg"
            val folder = when {
                isAudio -> "Music/Lyd Backup"
                isVideo -> "Movies/Lyd Backup"
                else -> "Pictures/Lyd Backup"
            }
            val alreadyPresent = context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(displayName, "$folder/"),
                null
            )?.use { it.moveToFirst() } ?: false
            if (alreadyPresent) continue
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val destination = context.contentResolver.insert(collection, values)
                ?: throw IOException("Android could not create a destination for $displayName.")
            try {
                val copied = zip.getInputStream(source).use { input ->
                    context.contentResolver.openOutputStream(destination, "w")?.use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MAX_MEDIA_ITEM_BYTES) throw IOException("A media item exceeds the 1 GB restore limit.")
                            output.write(buffer, 0, count)
                        }
                        total
                    } ?: throw IOException("Could not write restored media: $displayName")
                }
                if (copied == 0L) throw IOException("The media item is empty: $displayName")
                val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                context.contentResolver.update(destination, ready, null, null)
                restored++
            } catch (error: Exception) {
                context.contentResolver.delete(destination, null, null)
                throw error
            }
        }
        return restored
    }
}


object BackupSettingsRestorer {
    private val allowedKeys = setOf(
        Settings.System.FONT_SCALE,
        Settings.System.SCREEN_BRIGHTNESS,
        Settings.System.SCREEN_BRIGHTNESS_MODE,
        Settings.System.SCREEN_OFF_TIMEOUT,
        Settings.System.ACCELEROMETER_ROTATION,
        Settings.System.TIME_12_24,
        Settings.System.DATE_FORMAT,
        Settings.System.SOUND_EFFECTS_ENABLED,
        Settings.System.HAPTIC_FEEDBACK_ENABLED,
        Settings.System.VIBRATE_WHEN_RINGING
    )

    fun restore(context: Context, settings: JSONArray): Int {
        if (!Settings.System.canWrite(context)) {
            throw SecurityException("Allow Lyd Android Backup to modify system settings, then try again.")
        }
        var restored = 0
        for (i in 0 until settings.length()) {
            val item = settings.optJSONObject(i) ?: continue
            val key = item.optString("key")
            val value = item.optString("value")
            if (key !in allowedKeys || value == "null") continue
            if (Settings.System.putString(context.contentResolver, key, value)) restored++
        }
        return restored
    }
}


object BackupSmsRestorer {
    fun restore(context: Context, messages: JSONArray): Int {
        val resolver = context.contentResolver
        var restored = 0
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            val address = message.optString("address").takeIf { it.isNotBlank() && it != "null" } ?: continue
            val body = message.optString("body").takeIf { it != "null" } ?: ""
            val date = message.optLong("date_epoch_ms", 0L)
            if (date <= 0L) continue
            val type = message.optInt("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            if (type !in Telephony.Sms.MESSAGE_TYPE_INBOX..Telephony.Sms.MESSAGE_TYPE_QUEUED) continue
            val existing = resolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID),
                "${Telephony.Sms.ADDRESS}=? AND ${Telephony.Sms.DATE}=? AND ${Telephony.Sms.BODY}=? AND ${Telephony.Sms.TYPE}=?",
                arrayOf(address, date.toString(), body, type.toString()),
                null
            )?.use { it.moveToFirst() } ?: false
            if (existing) continue
            val threadId = Telephony.Threads.getOrCreateThreadId(context, address)
            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.DATE, date)
                put(Telephony.Sms.DATE_SENT, message.optLong("date_sent_epoch_ms", date))
                put(Telephony.Sms.TYPE, type)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.READ, if (message.optBoolean("read", false)) 1 else 0)
                put(Telephony.Sms.SEEN, if (message.optBoolean("read", false)) 1 else 0)
                put(Telephony.Sms.THREAD_ID, threadId)
                put(Telephony.Sms.STATUS, -1)
            }
            if (resolver.insert(Telephony.Sms.CONTENT_URI, values) == null) {
                throw IllegalStateException("Android did not accept SMS record ${index + 1}.")
            }
            restored++
        }
        return restored
    }
}


object BackupMmsRestorer {
    private const val MAX_PART_BYTES = 1_073_741_824L

    fun restore(context: Context, messages: JSONArray, archive: File): Int {
        val resolver = context.contentResolver
        var restored = 0
        ZipFile(archive).use { zip ->
            for (index in 0 until messages.length()) {
                val message = messages.optJSONObject(index) ?: continue
                val dateSeconds = message.optLong("date_epoch_seconds", 0L)
                if (dateSeconds <= 0L) continue
                val box = message.optInt("message_box", 1)
                if (box !in 1..4) continue
                val subject = message.optString("subject").takeIf { it.isNotBlank() && it != "null" }
                val duplicateSelection = if (subject == null) "date=? AND msg_box=? AND sub IS NULL" else "date=? AND msg_box=? AND sub=?"
                val duplicateArguments = if (subject == null) {
                    arrayOf(dateSeconds.toString(), box.toString())
                } else {
                    arrayOf(dateSeconds.toString(), box.toString(), subject)
                }
                val duplicate = resolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf("_id"),
                    duplicateSelection,
                    duplicateArguments,
                    null
                )?.use { it.moveToFirst() } ?: false
                if (duplicate) continue

                val addresses = message.optJSONArray("addresses") ?: JSONArray()
                val participants = linkedSetOf<String>()
                for (addressIndex in 0 until addresses.length()) {
                    val address = addresses.optJSONObject(addressIndex)?.optString("address")
                    if (!address.isNullOrBlank() && address != "null" && address != "insert-address-token") {
                        participants.add(address)
                    }
                }
                val threadId = if (participants.isNotEmpty()) {
                    Telephony.Threads.getOrCreateThreadId(context, participants)
                } else {
                    Telephony.Threads.getOrCreateThreadId(context, "unknown")
                }

                val values = ContentValues().apply {
                    put("msg_box", box)
                    put("thread_id", threadId)
                    put("m_type", message.optInt("message_type", 0))
                    put("date", dateSeconds)
                    put("date_sent", message.optLong("date_sent_epoch_seconds", dateSeconds))
                    put("read", if (message.optBoolean("read", false)) 1 else 0)
                    put("seen", if (message.optBoolean("read", false)) 1 else 0)
                    subject?.let { put("sub", it) }
                    message.optString("content_type").takeIf { it.isNotBlank() && it != "null" }?.let { put("ct", it) }
                    put("m_size", message.optLong("size_bytes", 0L).coerceAtLeast(0L))
                }
                val messageUri = resolver.insert(Telephony.Mms.CONTENT_URI, values)
                    ?: throw IOException("Android did not accept MMS record ${index + 1}.")
                try {
                    val messageId = android.content.ContentUris.parseId(messageUri)
                    for (i in 0 until addresses.length()) {
                        val address = addresses.optJSONObject(i) ?: continue
                        val value = address.optString("address").takeIf { it.isNotBlank() && it != "null" } ?: continue
                        val addressValues = ContentValues().apply {
                            put("msg_id", messageId)
                            put("address", value)
                            put("type", address.optInt("type", 151))
                            put("charset", address.optInt("charset", 106))
                        }
                        if (resolver.insert(Telephony.Mms.CONTENT_URI.buildUpon().appendPath(messageId.toString()).appendPath("addr").build(), addressValues) == null) {
                            throw IOException("Android could not restore an MMS address.")
                        }
                    }

                    val parts = message.optJSONArray("parts") ?: JSONArray()
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        val partValues = ContentValues().apply {
                            put("mid", messageId)
                            put("seq", part.optInt("sequence", i))
                            put("ct", part.optString("content_type").takeIf { it.isNotBlank() && it != "null" } ?: "application/octet-stream")
                            put("chset", part.optInt("charset", 106))
                            part.optString("name").takeIf { it.isNotBlank() && it != "null" }?.let { put("name", it) }
                            part.optString("filename").takeIf { it.isNotBlank() && it != "null" }?.let { put("fn", it) }
                            part.optString("text").takeIf { it.isNotBlank() && it != "null" }?.let { put("text", it) }
                        }
                        val partUri = resolver.insert(Telephony.Mms.Part.CONTENT_URI, partValues)
                            ?: throw IOException("Android could not create an MMS part.")
                        val archivePath = part.optString("archive_path")
                        if (archivePath.isNotBlank() && archivePath != "null") {
                            if (!archivePath.startsWith("mms/parts/") || archivePath.contains("..") || archivePath.startsWith("/")) {
                                throw IOException("The MMS attachment path is invalid.")
                            }
                            val source = zip.getEntry(archivePath) ?: throw IOException("An MMS attachment is missing from the archive.")
                            if (source.size > MAX_PART_BYTES) throw IOException("An MMS attachment exceeds the 1 GB restore limit.")
                            zip.getInputStream(source).use { input ->
                                resolver.openOutputStream(partUri, "w")?.use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        if (total > MAX_PART_BYTES) throw IOException("An MMS attachment exceeds the 1 GB restore limit.")
                                        output.write(buffer, 0, count)
                                    }
                                } ?: throw IOException("Android could not write an MMS attachment.")
                            }
                        }
                    }
                    restored++
                } catch (error: Exception) {
                    resolver.delete(messageUri, null, null)
                    throw error
                }
            }
        }
        return restored
    }
}


/**
 * Restores raw incoming MMS WAP Push payloads to app-private storage for later recovery.
 * This does not decode them or make them appear in the system messaging inbox.
 */
object BackupPendingMmsRestorer {
    private const val MAX_PAYLOAD_BYTES = 32L * 1024 * 1024

    fun restore(context: Context, entries: JSONArray, archive: File): Int {
        if (entries.length() == 0) return 0
        val directory = File(context.filesDir, "pending-mms").apply { mkdirs() }
        var restored = 0
        ZipFile(archive).use { zip ->
            for (index in 0 until entries.length()) {
                val item = entries.optJSONObject(index) ?: continue
                val path = item.optString("archive_path")
                if (!path.startsWith("pending-mms/") || path.contains("..") || path.startsWith("/")) {
                    throw IOException("A retained MMS payload path is invalid.")
                }
                val source = zip.getEntry(path) ?: throw IOException("A retained MMS payload is missing from the archive.")
                if (source.size < 0 || source.size > MAX_PAYLOAD_BYTES) {
                    throw IOException("A retained MMS payload exceeds the 32 MB restore limit.")
                }
                val target = File(directory, "restored-${System.currentTimeMillis()}-$index.pdu")
                try {
                    zip.getInputStream(source).use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > MAX_PAYLOAD_BYTES) throw IOException("A retained MMS payload exceeds the 32 MB restore limit.")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    restored++
                } catch (error: Exception) {
                    target.delete()
                    throw error
                }
            }
        }
        return restored
    }
}




/** Restores events into a writable calendar available on the destination device. */
object BackupCalendarRestorer {
    fun restore(context: Context, entries: JSONArray): Int {
        val resolver = context.contentResolver
        val calendars = mutableListOf<JSONObject>()
        resolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.ACCOUNT_NAME,
                CalendarContract.Calendars.ACCOUNT_TYPE,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
            ),
            "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) calendars += JSONObject()
                .put("id", cursor.getLong(0))
                .put("account_name", cursor.getString(1))
                .put("account_type", cursor.getString(2))
                .put("display_name", cursor.getString(3))
        }
        if (calendars.isEmpty() && entries.length() > 0) {
            throw IOException("No writable calendar is available. Add or enable a calendar that allows event creation, then try again.")
        }
        var restored = 0
        for (index in 0 until entries.length()) {
            val event = entries.optJSONObject(index) ?: continue
            val sourceCalendar = event.optJSONObject("calendar") ?: JSONObject()
            val targetCalendar = calendars.firstOrNull {
                it.optString("account_name") == sourceCalendar.optString("account_name") &&
                    it.optString("account_type") == sourceCalendar.optString("account_type") &&
                    it.optString("display_name") == sourceCalendar.optString("display_name")
            } ?: calendars.first()
            val calendarId = targetCalendar.getLong("id")
            val start = event.optLong("dtstart", 0L)
            if (start <= 0L) continue
            val title = event.optString("title").takeIf { it != "null" } ?: ""
            val duplicate = resolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events.CALENDAR_ID}=? AND ${CalendarContract.Events.DTSTART}=? AND ${CalendarContract.Events.TITLE}=?",
                arrayOf(calendarId.toString(), start.toString(), title), null
            )?.use { it.moveToFirst() } ?: false
            if (duplicate) continue
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, title)
                event.optString("description").takeIf { it != "null" }?.let { put(CalendarContract.Events.DESCRIPTION, it) }
                put(CalendarContract.Events.DTSTART, start)
                if (!event.isNull("dtend")) put(CalendarContract.Events.DTEND, event.optLong("dtend"))
                event.optString("event_timezone").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.EVENT_TIMEZONE, it) }
                event.optString("event_end_timezone").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.EVENT_END_TIMEZONE, it) }
                put(CalendarContract.Events.ALL_DAY, if (event.optBoolean("all_day")) 1 else 0)
                event.optString("event_location").takeIf { it != "null" }?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
                put(CalendarContract.Events.STATUS, event.optInt("status", CalendarContract.Events.STATUS_CONFIRMED))
                put(CalendarContract.Events.AVAILABILITY, event.optInt("availability", CalendarContract.Events.AVAILABILITY_BUSY))
                put(CalendarContract.Events.ACCESS_LEVEL, event.optInt("access_level", CalendarContract.Events.ACCESS_DEFAULT))
                event.optString("rrule").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.RRULE, it) }
                event.optString("rdate").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.RDATE, it) }
                event.optString("exdate").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.EXDATE, it) }
                event.optString("duration").takeIf { it.isNotBlank() && it != "null" }?.let { put(CalendarContract.Events.DURATION, it) }
                // Organizer is provider-managed on many Android calendar implementations.
                if (!event.isNull("event_color")) put(CalendarContract.Events.EVENT_COLOR, event.optInt("event_color"))
            }
            val eventUri = resolver.insert(CalendarContract.Events.CONTENT_URI, values)
                ?: throw IOException("Android did not accept calendar event ${index + 1}.")
            try {
                val eventId = android.content.ContentUris.parseId(eventUri)
                val attendees = event.optJSONArray("attendees") ?: JSONArray()
                for (i in 0 until attendees.length()) {
                    val attendee = attendees.optJSONObject(i) ?: continue
                    val email = attendee.optString("email").takeIf { it.isNotBlank() && it != "null" } ?: continue
                    val attendeeValues = ContentValues().apply {
                        put(CalendarContract.Attendees.EVENT_ID, eventId)
                        put(CalendarContract.Attendees.ATTENDEE_EMAIL, email)
                        attendee.optString("name").takeIf { it != "null" }?.let { put(CalendarContract.Attendees.ATTENDEE_NAME, it) }
                        put(CalendarContract.Attendees.ATTENDEE_RELATIONSHIP, attendee.optInt("relationship", CalendarContract.Attendees.RELATIONSHIP_NONE))
                        put(CalendarContract.Attendees.ATTENDEE_TYPE, attendee.optInt("type", CalendarContract.Attendees.TYPE_NONE))
                        put(CalendarContract.Attendees.ATTENDEE_STATUS, attendee.optInt("status", CalendarContract.Attendees.ATTENDEE_STATUS_NONE))
                    }
                    resolver.insert(CalendarContract.Attendees.CONTENT_URI, attendeeValues)
                        ?: throw IOException("Android could not restore a calendar attendee.")
                }
                val reminders = event.optJSONArray("reminders") ?: JSONArray()
                for (i in 0 until reminders.length()) {
                    val reminder = reminders.optJSONObject(i) ?: continue
                    val reminderValues = ContentValues().apply {
                        put(CalendarContract.Reminders.EVENT_ID, eventId)
                        put(CalendarContract.Reminders.MINUTES, reminder.optInt("minutes", 10).coerceAtLeast(0))
                        put(CalendarContract.Reminders.METHOD, reminder.optInt("method", CalendarContract.Reminders.METHOD_ALERT))
                    }
                    resolver.insert(CalendarContract.Reminders.CONTENT_URI, reminderValues)
                        ?: throw IOException("Android could not restore a calendar reminder.")
                }
                restored++
            } catch (error: Exception) {
                resolver.delete(eventUri, null, null)
                throw error
            }
        }
        return restored
    }
}

/** Restores archived user documents beneath a folder explicitly chosen in the SAF picker. */
object BackupDocumentRestorer {
    private const val MAX_DOCUMENT_BYTES = 1_073_741_824L
    private const val MAX_TOTAL_BYTES = 10_737_418_240L

    fun restore(context: Context, entries: JSONArray, archive: File, destinationTree: Uri): Int {
        val root = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, destinationTree)
            ?: throw IOException("The selected destination folder is unavailable.")
        if (!root.isDirectory || !root.canWrite()) throw SecurityException("The selected destination folder is not writable.")
        var restored = 0
        var totalBytes = 0L
        if (entries.length() > 100_000) throw IOException("The archive contains more than 100,000 documents.")
        ZipFile(archive).use { zip ->
            for (index in 0 until entries.length()) {
                val item = entries.optJSONObject(index) ?: continue
                val archivePath = item.optString("archive_path")
                if (!archivePath.startsWith("documents/") || archivePath.contains("..") || archivePath.startsWith("/")) {
                    throw IOException("A document archive path is invalid.")
                }
                val source = zip.getEntry(archivePath) ?: throw IOException("A document is missing from the archive.")
                if (source.size < 0 || source.size > MAX_DOCUMENT_BYTES) throw IOException("A document exceeds the 1 GB restore limit.")
                val relative = item.optString("relative_path").replace('\\', '/')
                val segments = relative.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
                if (segments.isEmpty() || segments.size > 33 || segments.size != relative.split('/').size) throw IOException("A document path is invalid or nested too deeply.")
                var parent = root
                for (segment in segments.dropLast(1)) {
                    val safeSegment = segment.filter { it.isLetterOrDigit() || it in " ._()-" }.take(120).ifBlank { "Folder" }
                    parent = parent.findFile(safeSegment)?.takeIf { it.isDirectory }
                        ?: parent.createDirectory(safeSegment)
                        ?: throw IOException("Could not create folder $safeSegment.")
                }
                val rawName = segments.last().filter { it.isLetterOrDigit() || it in " ._()-" }.take(180).ifBlank { "restored-document-$index" }
                val base = rawName.substringBeforeLast('.', rawName)
                val extension = rawName.substringAfterLast('.', "").takeIf { it.isNotBlank() }?.let { ".$it" } ?: ""
                var name = rawName
                var suffix = 1
                while (parent.findFile(name) != null) {
                    name = "$base (restored $suffix)$extension"
                    suffix++
                    if (suffix > 1000) throw IOException("Could not find a unique filename for $rawName.")
                }
                val mime = item.optString("mime_type").takeIf { it.isNotBlank() && it != "null" } ?: "application/octet-stream"
                val output = parent.createFile(mime, name) ?: throw IOException("Could not create $name.")
                try {
                    zip.getInputStream(source).use { input ->
                        context.contentResolver.openOutputStream(output.uri, "w")?.use { stream ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied += count
                                totalBytes += count
                                if (copied > MAX_DOCUMENT_BYTES || totalBytes > MAX_TOTAL_BYTES) {
                                    throw IOException("Documents exceed the configured restore size limit.")
                                }
                                stream.write(buffer, 0, count)
                            }
                        } ?: throw IOException("Could not write $name.")
                    }
                    restored++
                } catch (error: Exception) {
                    output.delete()
                    throw error
                }
            }
        }
        return restored
    }
}

