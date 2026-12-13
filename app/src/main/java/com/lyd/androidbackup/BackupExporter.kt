package com.lyd.androidbackup

import android.content.Context
import android.bluetooth.BluetoothManager
import androidx.documentfile.provider.DocumentFile
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.provider.MediaStore
import android.provider.Settings
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes an authenticated encrypted archive containing a ZIP payload. Each category
 * is isolated so a permission or provider failure is recorded in the manifest.
 */
object BackupExporter {
    fun export(context: Context, destination: Uri, selected: Set<String>, password: CharArray, documentsTree: Uri? = null) {
        val resolver = context.contentResolver
        val report = JSONObject()
        val createdAt = System.currentTimeMillis()

        require(password.size >= 12) { "Choose a backup password with at least 12 characters." }
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val keySpec = PBEKeySpec(password, salt, 210_000, 256)
        val keyBytes = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded
        } finally {
            keySpec.clearPassword()
            password.fill('\u0000')
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        }
        keyBytes.fill(0)
        val raw = resolver.openOutputStream(destination, "w")
            ?: throw IllegalStateException("Could not open the selected backup destination.")
        raw.use { output ->
            output.write("LYDBKUP1".toByteArray(Charsets.US_ASCII))
            output.write(salt)
            output.write(iv)
            CipherOutputStream(output, cipher).use { encrypted ->
            ZipOutputStream(ArchiveLimitOutputStream(encrypted, MAX_ARCHIVE_BYTES)).use { zip ->
                fun addJson(name: String, data: JSONArray) {
                    zip.putNextEntry(ZipEntry(name))
                    val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))
                    writer.write(data.toString(2))
                    writer.flush()
                    zip.closeEntry()
                }

                fun runCategory(id: String, file: String, block: () -> JSONArray) {
                    if (id !in selected) return
                    try {
                        val data = block()
                        addJson(file, data)
                        report.put(id, JSONObject().put("status", "success").put("records", data.length()))
                    } catch (e: ArchiveSizeLimitException) {
                        throw e
                    } catch (e: SecurityException) {
                        report.put(id, JSONObject().put("status", "permission_denied").put("detail", e.message ?: "Permission denied"))
                    } catch (e: Exception) {
                        report.put(id, JSONObject().put("status", "error").put("detail", e.message ?: e.javaClass.simpleName))
                    }
                }

                runCategory("contacts", "contacts.json") { exportContacts(context, zip) }
                runCategory("call_logs", "call-logs.json") { exportCallLogs(context) }
                runCategory("sms", "sms.json") { exportSms(context) }
                if ("sms" in selected) {
                    try {
                        val mms = exportMms(context, zip)
                        addJson("mms.json", mms)
                        report.put("mms", JSONObject().put("status", "success").put("records", mms.length()))
                    } catch (e: ArchiveSizeLimitException) {
                        throw e
                    } catch (e: SecurityException) {
                        report.put("mms", JSONObject().put("status", "permission_denied").put("detail", e.message ?: "MMS permission denied"))
                    } catch (e: Exception) {
                        report.put("mms", JSONObject().put("status", "error").put("detail", e.message ?: e.javaClass.simpleName))
                    }
                }

                if ("sms" in selected) {
                    try {
                        val pending = exportPendingMms(context, zip)
                        addJson("pending-mms.json", pending)
                        report.put("pending_mms", JSONObject()
                            .put("status", "success")
                            .put("records", pending.length())
                            .put("detail", "Raw incoming MMS payloads are preserved for later recovery; they are not decoded into the messaging inbox."))
                    } catch (e: ArchiveSizeLimitException) {
                        throw e
                    } catch (e: Exception) {
                        report.put("pending_mms", JSONObject().put("status", "error").put("detail", e.message ?: e.javaClass.simpleName))
                    }
                }
                runCategory("calendar", "calendar-events.json") { exportCalendarEvents(context) }
                runCategory("apps", "installed-apps.json") { exportApps(context) }
                runCategory("settings", "device-settings.json") { exportSettings(context) }
                runCategory("bluetooth", "bluetooth-devices.json") { exportBluetoothDevices(context) }

                if ("documents" in selected) {
                    try {
                        val tree = documentsTree?.let { DocumentFile.fromTreeUri(context, it) }
                            ?: throw IllegalStateException("Choose a documents folder before starting this backup.")
                        if (!tree.isDirectory || !tree.canRead()) throw SecurityException("The selected documents folder is not readable.")
                        val index = exportDocuments(context, tree, zip)
                        addJson("documents-index.json", index)
                        report.put("documents", JSONObject().put("status", "success").put("records", index.length()))
                    } catch (e: ArchiveSizeLimitException) {
                        throw e
                    } catch (e: SecurityException) {
                        report.put("documents", JSONObject().put("status", "permission_denied").put("detail", e.message ?: "Folder access denied"))
                    } catch (e: Exception) {
                        report.put("documents", JSONObject().put("status", "error").put("detail", e.message ?: e.javaClass.simpleName))
                    }
                }

                fun exportMediaCategory(id: String, collections: List<Pair<android.net.Uri, String>>) {
                    if (id !in selected) return
                    try {
                        val index = JSONArray()
                        var categoryBytes = 0L
                        val maxCategoryBytes = 10L * 1024 * 1024 * 1024
                        val columns = arrayOf(
                            MediaStore.MediaColumns._ID,
                            MediaStore.MediaColumns.DISPLAY_NAME,
                            MediaStore.MediaColumns.MIME_TYPE,
                            MediaStore.MediaColumns.SIZE,
                            MediaStore.MediaColumns.DATE_ADDED,
                            MediaStore.MediaColumns.RELATIVE_PATH
                        )
                        for ((collection, folder) in collections) {
                            resolver.query(collection, columns, null, null, "${MediaStore.MediaColumns.DATE_ADDED} ASC")?.use { cursor ->
                                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                                val mimeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                                val pathColumn = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
                                while (cursor.moveToNext()) {
                                    val mediaId = cursor.getLong(idColumn)
                                    val displayName = cursor.getString(nameColumn) ?: "media"
                                    val mediaSize = cursor.getLong(sizeColumn)
                                    // Keep each exported media entry within the archive reader's
                                    // 1 GiB per-entry verification limit.
                                    if (mediaSize < 0L || mediaSize > 1_073_741_824L) {
                                        throw IllegalStateException(
                                            "Media item $displayName has an unknown or unsupported size (maximum 1 GiB)."
                                        )
                                    }
                                    val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                                    val contentUri = collection.buildUpon().appendPath(mediaId.toString()).build()
                                    val entryName = "$folder/${mediaId}_$safeName"
                                    resolver.openInputStream(contentUri)?.use { input ->
                                        zip.putNextEntry(ZipEntry(entryName))
                                        var copied = 0L
                                        try {
                                            val buffer = ByteArray(64 * 1024)
                                            while (true) {
                                                val count = input.read(buffer)
                                                if (count < 0) break
                                                copied += count
                                                categoryBytes += count
                                                if (copied > 1_073_741_824L) {
                                                    throw IllegalStateException("$displayName exceeds the 1 GiB per-file backup limit.")
                                                }
                                                if (categoryBytes > maxCategoryBytes) {
                                                    throw IllegalStateException("The $id category exceeds the 10 GiB backup limit.")
                                                }
                                                zip.write(buffer, 0, count)
                                            }
                                        } finally {
                                            zip.closeEntry()
                                        }
                                        if (copied != mediaSize) {
                                            throw IllegalStateException("$displayName changed or reported an inconsistent size during backup.")
                                        }
                                    } ?: throw IllegalStateException("Could not read media item $displayName")
                                    index.put(JSONObject()
                                        .put("archive_path", entryName)
                                        .put("display_name", displayName)
                                        .put("mime_type", cursor.getString(mimeColumn))
                                        .put("size_bytes", mediaSize)
                                        .put("date_added_epoch_seconds", cursor.getLong(dateColumn))
                                        .put("relative_path", cursor.getString(pathColumn)))
                                }
                            }
                        }
                        addJson("$id-index.json", index)
                        report.put(id, JSONObject().put("status", "success").put("records", index.length()))
                    } catch (e: ArchiveSizeLimitException) {
                        throw e
                    } catch (e: SecurityException) {
                        report.put(id, JSONObject().put("status", "permission_denied").put("detail", e.message ?: "Media permission denied"))
                    } catch (e: Exception) {
                        report.put(id, JSONObject().put("status", "error").put("detail", e.message ?: e.javaClass.simpleName))
                    }
                }

                exportMediaCategory("photos", listOf(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "media/photos",
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "media/videos"
                ))
                exportMediaCategory("audio", listOf(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "media/audio"
                ))

                if ("rcs" in selected) {
                    report.put("rcs", JSONObject().put("status", "unsupported")
                        .put("detail", "RCS messages are not exposed through a general public Android API."))
                }

                val manifest = JSONObject()
                    .put("format", "lydbackup")
                    .put("format_version", 1)
                    .put("created_at_epoch_ms", createdAt)
                    .put("device", JSONObject()
                        .put("manufacturer", android.os.Build.MANUFACTURER)
                        .put("model", android.os.Build.MODEL)
                        .put("android_release", android.os.Build.VERSION.RELEASE)
                        .put("sdk_int", android.os.Build.VERSION.SDK_INT))
                    .put("categories", report)

                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            }
        }
    }


    /** Exports calendar events with their attendees and reminder rules. */
    private fun exportCalendarEvents(context: Context): JSONArray {
        val resolver = context.contentResolver
        val result = JSONArray()
        val calendars = mutableMapOf<Long, JSONObject>()
        resolver.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                android.provider.CalendarContract.Calendars._ID,
                android.provider.CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                android.provider.CalendarContract.Calendars.ACCOUNT_NAME,
                android.provider.CalendarContract.Calendars.ACCOUNT_TYPE
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                calendars[cursor.getLong(0)] = JSONObject()
                    .put("display_name", cursor.getString(1))
                    .put("account_name", cursor.getString(2))
                    .put("account_type", cursor.getString(3))
            }
        }
        val eventColumns = arrayOf(
            android.provider.CalendarContract.Events._ID,
            android.provider.CalendarContract.Events.CALENDAR_ID,
            android.provider.CalendarContract.Events.TITLE,
            android.provider.CalendarContract.Events.DESCRIPTION,
            android.provider.CalendarContract.Events.DTSTART,
            android.provider.CalendarContract.Events.DTEND,
            android.provider.CalendarContract.Events.EVENT_TIMEZONE,
            android.provider.CalendarContract.Events.EVENT_END_TIMEZONE,
            android.provider.CalendarContract.Events.ALL_DAY,
            android.provider.CalendarContract.Events.EVENT_LOCATION,
            android.provider.CalendarContract.Events.STATUS,
            android.provider.CalendarContract.Events.AVAILABILITY,
            android.provider.CalendarContract.Events.ACCESS_LEVEL,
            android.provider.CalendarContract.Events.RRULE,
            android.provider.CalendarContract.Events.RDATE,
            android.provider.CalendarContract.Events.EXDATE,
            android.provider.CalendarContract.Events.DURATION,
            android.provider.CalendarContract.Events.ORGANIZER,
            android.provider.CalendarContract.Events.EVENT_COLOR
        )
        resolver.query(android.provider.CalendarContract.Events.CONTENT_URI, eventColumns, null, null,
            "${android.provider.CalendarContract.Events.DTSTART} ASC")?.use { cursor ->
            while (cursor.moveToNext()) {
                val eventId = cursor.getLong(0)
                val calendarId = cursor.getLong(1)
                val event = JSONObject()
                    .put("calendar", calendars[calendarId] ?: JSONObject())
                    .put("title", cursor.getString(2))
                    .put("description", cursor.getString(3))
                    .put("dtstart", cursor.getLong(4))
                    .put("dtend", if (cursor.isNull(5)) JSONObject.NULL else cursor.getLong(5))
                    .put("event_timezone", cursor.getString(6))
                    .put("event_end_timezone", cursor.getString(7))
                    .put("all_day", cursor.getInt(8) != 0)
                    .put("event_location", cursor.getString(9))
                    .put("status", cursor.getInt(10))
                    .put("availability", cursor.getInt(11))
                    .put("access_level", cursor.getInt(12))
                    .put("rrule", cursor.getString(13))
                    .put("rdate", cursor.getString(14))
                    .put("exdate", cursor.getString(15))
                    .put("duration", cursor.getString(16))
                    .put("organizer", cursor.getString(17))
                    .put("event_color", if (cursor.isNull(18)) JSONObject.NULL else cursor.getInt(18))
                    .put("attendees", JSONArray())
                    .put("reminders", JSONArray())
                resolver.query(
                    android.provider.CalendarContract.Attendees.CONTENT_URI,
                    arrayOf(
                        android.provider.CalendarContract.Attendees.ATTENDEE_NAME,
                        android.provider.CalendarContract.Attendees.ATTENDEE_EMAIL,
                        android.provider.CalendarContract.Attendees.ATTENDEE_RELATIONSHIP,
                        android.provider.CalendarContract.Attendees.ATTENDEE_TYPE,
                        android.provider.CalendarContract.Attendees.ATTENDEE_STATUS
                    ),
                    "${android.provider.CalendarContract.Attendees.EVENT_ID}=?",
                    arrayOf(eventId.toString()), null
                )?.use { attendees ->
                    while (attendees.moveToNext()) {
                        event.getJSONArray("attendees").put(JSONObject()
                            .put("name", attendees.getString(0))
                            .put("email", attendees.getString(1))
                            .put("relationship", attendees.getInt(2))
                            .put("type", attendees.getInt(3))
                            .put("status", attendees.getInt(4)))
                    }
                }
                resolver.query(
                    android.provider.CalendarContract.Reminders.CONTENT_URI,
                    arrayOf(android.provider.CalendarContract.Reminders.MINUTES, android.provider.CalendarContract.Reminders.METHOD),
                    "${android.provider.CalendarContract.Reminders.EVENT_ID}=?",
                    arrayOf(eventId.toString()), null
                )?.use { reminders ->
                    while (reminders.moveToNext()) {
                        event.getJSONArray("reminders").put(JSONObject()
                            .put("minutes", reminders.getInt(0))
                            .put("method", reminders.getInt(1)))
                    }
                }
                result.put(event)
            }
        }
        return result
    }

    private fun exportContacts(context: Context, zip: ZipOutputStream): JSONArray {
        val result = JSONArray()
        val resolver = context.contentResolver
        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.DISPLAY_NAME,
            ContactsContract.Contacts.HAS_PHONE_NUMBER
        )
        resolver.query(ContactsContract.Contacts.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
            val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME)
            val hasPhoneCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.HAS_PHONE_NUMBER)
            while (cursor.moveToNext()) {
                val id = cursor.getString(idCol)
                val contact = JSONObject()
                    .put("display_name", cursor.getString(nameCol))
                    .put("phones", JSONArray())
                    .put("emails", JSONArray())

                if (cursor.getInt(hasPhoneCol) > 0) {
                    resolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.TYPE),
                        "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID}=?",
                        arrayOf(id), null
                    )?.use { phones ->
                        while (phones.moveToNext()) {
                            contact.getJSONArray("phones").put(JSONObject()
                                .put("number", phones.getString(0))
                                .put("type", phones.getInt(1)))
                        }
                    }
                }
                resolver.query(
                    ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Email.ADDRESS, ContactsContract.CommonDataKinds.Email.TYPE),
                    "${ContactsContract.CommonDataKinds.Email.CONTACT_ID}=?",
                    arrayOf(id), null
                )?.use { emails ->
                    while (emails.moveToNext()) {
                        contact.getJSONArray("emails").put(JSONObject()
                            .put("address", emails.getString(0))
                            .put("type", emails.getInt(1)))
                    }
                }
                val dataColumns = arrayOf(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.Data.DATA1, ContactsContract.Data.DATA2,
                    ContactsContract.Data.DATA3, ContactsContract.Data.DATA4,
                    ContactsContract.Data.DATA5, ContactsContract.Data.DATA6,
                    ContactsContract.Data.DATA7, ContactsContract.Data.DATA8,
                    ContactsContract.Data.DATA9, ContactsContract.Data.DATA10,
                    ContactsContract.Data.DATA11, ContactsContract.Data.DATA12,
                    ContactsContract.Data.DATA13, ContactsContract.Data.DATA14
                )
                val dataRows = JSONArray()
                resolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    dataColumns,
                    "${ContactsContract.Data.CONTACT_ID}=?",
                    arrayOf(id),
                    null
                )?.use { rows ->
                    while (rows.moveToNext()) {
                        val mime = rows.getString(0) ?: continue
                        if (mime == ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE ||
                            mime == ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE ||
                            mime == ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE) continue
                        val values = JSONObject()
                        for (column in 1 until dataColumns.size) {
                            if (!rows.isNull(column)) values.put("data${column}", rows.getString(column))
                        }
                        dataRows.put(JSONObject().put("mime_type", mime).put("values", values))
                    }
                }
                resolver.query(
                    ContactsContract.Data.CONTENT_URI,
                    arrayOf(ContactsContract.CommonDataKinds.Photo.PHOTO),
                    "${ContactsContract.Data.CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                    arrayOf(id, ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE),
                    null
                )?.use { photos ->
                    if (photos.moveToFirst() && !photos.isNull(0)) {
                        val photoBytes = photos.getBlob(0)
                        if (photoBytes != null && photoBytes.isNotEmpty() && photoBytes.size <= 20 * 1024 * 1024) {
                            val archivePath = "contacts/photos/$id.bin"
                            zip.putNextEntry(ZipEntry(archivePath))
                            try { zip.write(photoBytes) } finally { zip.closeEntry() }
                            contact.put("photo_archive_path", archivePath)
                        }
                    }
                }
                contact.put("data_rows", dataRows)
                result.put(contact)
            }
        }
        return result
    }

    private fun exportCallLogs(context: Context): JSONArray {
        val result = JSONArray()
        val projection = arrayOf(
            CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION,
            CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME, CallLog.Calls.PHONE_ACCOUNT_ID
        )
        context.contentResolver.query(CallLog.Calls.CONTENT_URI, projection, null, null, "${CallLog.Calls.DATE} DESC")?.use { cursor ->
            while (cursor.moveToNext()) {
                result.put(JSONObject()
                    .put("number", cursor.getString(0))
                    .put("date_epoch_ms", cursor.getLong(1))
                    .put("duration_seconds", cursor.getLong(2))
                    .put("type", cursor.getInt(3))
                    .put("cached_name", cursor.getString(4))
                    .put("phone_account_id", cursor.getString(5)))
            }
        }
        return result
    }

    private fun exportSms(context: Context): JSONArray {
        val result = JSONArray()
        val projection = arrayOf(
            Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.DATE_SENT,
            Telephony.Sms.TYPE, Telephony.Sms.BODY, Telephony.Sms.READ,
            Telephony.Sms.THREAD_ID
        )
        context.contentResolver.query(Telephony.Sms.CONTENT_URI, projection, null, null, "${Telephony.Sms.DATE} ASC")?.use { cursor ->
            while (cursor.moveToNext()) {
                result.put(JSONObject()
                    .put("address", cursor.getString(0))
                    .put("date_epoch_ms", cursor.getLong(1))
                    .put("date_sent_epoch_ms", cursor.getLong(2))
                    .put("type", cursor.getInt(3))
                    .put("body", cursor.getString(4))
                    .put("read", cursor.getInt(5) != 0)
                    .put("thread_id", cursor.getLong(6)))
            }
        }
        return result
    }


    /**
     * Exports MMS headers, addresses and parts while Lyd holds the default SMS role.
     * Binary parts are stored as independent ZIP entries; text parts remain in the index.
     */
    private fun exportMms(context: Context, zip: ZipOutputStream): JSONArray {
        val resolver = context.contentResolver
        val result = JSONArray()
        val projection = arrayOf("_id", "date", "msg_box", "sub", "ct", "m_size", "date_sent", "read", "m_type")
        resolver.query(Telephony.Mms.CONTENT_URI, projection, null, null, "date ASC")?.use { messages ->
            while (messages.moveToNext()) {
                val messageId = messages.getLong(0)
                val item = JSONObject()
                    .put("date_epoch_seconds", messages.getLong(1))
                    .put("message_box", messages.getInt(2))
                    .put("subject", messages.getString(3))
                    .put("content_type", messages.getString(4))
                    .put("size_bytes", messages.getLong(5))
                    .put("date_sent_epoch_seconds", messages.getLong(6))
                    .put("read", messages.getInt(7) != 0)
                    .put("message_type", messages.getInt(8))
                    .put("addresses", JSONArray())
                    .put("parts", JSONArray())

                resolver.query(
                    Telephony.Mms.CONTENT_URI.buildUpon().appendPath(messageId.toString()).appendPath("addr").build(),
                    arrayOf("address", "type", "charset"),
                    "msg_id=?",
                    arrayOf(messageId.toString()),
                    null
                )?.use { addresses ->
                    while (addresses.moveToNext()) {
                        item.getJSONArray("addresses").put(JSONObject()
                            .put("address", addresses.getString(0))
                            .put("type", addresses.getInt(1))
                            .put("charset", addresses.getInt(2)))
                    }
                }

                resolver.query(
                    Telephony.Mms.Part.CONTENT_URI,
                    arrayOf("_id", "seq", "ct", "name", "fn", "text", "chset"),
                    "mid=?",
                    arrayOf(messageId.toString()),
                    "seq ASC"
                )?.use { parts ->
                    while (parts.moveToNext()) {
                        val partId = parts.getLong(0)
                        val contentType = parts.getString(2) ?: "application/octet-stream"
                        val part = JSONObject()
                            .put("sequence", parts.getInt(1))
                            .put("content_type", contentType)
                            .put("name", parts.getString(3))
                            .put("filename", parts.getString(4))
                            .put("charset", parts.getInt(6))
                        val text = parts.getString(5)
                        if (text != null) {
                            part.put("text", text)
                        } else {
                            val partUri = android.content.ContentUris.withAppendedId(Telephony.Mms.Part.CONTENT_URI, partId)
                            val archivePath = "mms/parts/${messageId}_${partId}.bin"
                            resolver.openInputStream(partUri)?.use { input ->
                                zip.putNextEntry(ZipEntry(archivePath))
                                try {
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        total += count
                                        if (total > 1_073_741_824L) throw IllegalStateException("An MMS attachment exceeds the 1 GB backup limit.")
                                        zip.write(buffer, 0, count)
                                    }
                                } finally {
                                    zip.closeEntry()
                                }
                            } ?: throw IllegalStateException("Could not read MMS part $partId.")
                            part.put("archive_path", archivePath)
                        }
                        item.getJSONArray("parts").put(part)
                    }
                }
                result.put(item)
            }
        }
        return result
    }


    /**
     * Preserves raw WAP Push payloads retained by the temporary SMS-role receiver.
     * The payloads are not decoded or inserted into Android's MMS provider.
     */
    private fun exportPendingMms(context: Context, zip: ZipOutputStream): JSONArray {
        val result = JSONArray()
        val directory = java.io.File(context.filesDir, "pending-mms")
        if (!directory.exists()) return result
        val files = directory.listFiles()?.filter { it.isFile && it.extension == "pdu" }?.sortedBy { it.name }
            ?: return result
        for ((index, file) in files.withIndex()) {
            val archivePath = "pending-mms/payload-$index.pdu"
            zip.putNextEntry(ZipEntry(archivePath))
            try {
                file.inputStream().use { input ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 32L * 1024 * 1024) throw IllegalStateException("A retained incoming MMS payload exceeds 32 MB.")
                        zip.write(buffer, 0, count)
                    }
                }
            } finally {
                zip.closeEntry()
            }
            result.put(JSONObject()
                .put("archive_path", archivePath)
                .put("original_name", file.name)
                .put("size_bytes", file.length())
                .put("last_modified_epoch_ms", file.lastModified()))
        }
        return result
    }



    private class ArchiveSizeLimitException : java.io.IOException(
        "The backup archive exceeds the 1 GiB size limit. Reduce the selected data and try again."
    )

    /** Counts the compressed ZIP payload, excluding the encryption header and GCM tag. */
    private class ArchiveLimitOutputStream(
        output: java.io.OutputStream,
        private val limit: Long
    ) : java.io.FilterOutputStream(output) {
        private var written = 0L

        override fun write(value: Int) {
            ensureCapacity(1)
            out.write(value)
            written++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            ensureCapacity(length)
            out.write(buffer, offset, length)
            written += length
        }

        private fun ensureCapacity(length: Int) {
            if (length < 0 || written > limit - length) throw ArchiveSizeLimitException()
        }
    }

    private const val MAX_ARCHIVE_BYTES = 1_073_741_824L
    private const val MAX_DOCUMENT_BYTES = 1_073_741_824L
    private const val MAX_DOCUMENT_TOTAL_BYTES = 10_737_418_240L

    /** Exports files beneath a user-selected SAF tree; only relative names enter the archive. */
    private fun exportDocuments(context: Context, root: DocumentFile, zip: ZipOutputStream): JSONArray {
        val result = JSONArray()
        var totalBytes = 0L
        var fileNumber = 0
        fun visit(directory: DocumentFile, parentPath: String, depth: Int) {
            if (depth > 32) throw IllegalStateException("The selected documents folder is nested more than 32 levels.")
            for (child in directory.listFiles()) {
                if (fileNumber >= 100_000) throw IllegalStateException("The selected folder contains more than 100,000 files.")
                val name = (child.name ?: "document")
                    .replace(Regex("[\\\\/\\u0000-\\u001F]"), "_").take(240)
                val relative = if (parentPath.isEmpty()) name else "$parentPath/$name"
                if (child.isDirectory) {
                    visit(child, relative, depth + 1)
                    continue
                }
                if (!child.isFile) continue
                val reportedSize = child.length()
                if (reportedSize > MAX_DOCUMENT_BYTES) throw IllegalStateException("$name exceeds the 1 GB per-file backup limit.")
                val archivePath = "documents/file-$fileNumber"
                fileNumber++
                zip.putNextEntry(ZipEntry(archivePath))
                var copied = 0L
                try {
                    val input = context.contentResolver.openInputStream(child.uri)
                        ?: throw IllegalStateException("Could not read $relative.")
                    input.use {
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = it.read(buffer)
                            if (count < 0) break
                            copied += count
                            totalBytes += count
                            if (copied > MAX_DOCUMENT_BYTES) throw IllegalStateException("$name exceeds the 1 GB per-file backup limit.")
                            if (totalBytes > MAX_DOCUMENT_TOTAL_BYTES) throw IllegalStateException("Documents exceed the 10 GB total backup limit.")
                            zip.write(buffer, 0, count)
                        }
                    }
                } finally {
                    zip.closeEntry()
                }
                if (reportedSize >= 0L && copied != reportedSize) {
                    throw IllegalStateException("$name changed or reported an inconsistent size during backup.")
                }
                result.put(JSONObject()
                    .put("archive_path", archivePath)
                    .put("relative_path", relative)
                    .put("display_name", name)
                    .put("mime_type", child.type ?: "application/octet-stream")
                    .put("size_bytes", copied))
            }
        }
        visit(root, "", 0)
        return result
    }


    /** Exports bonded-device references; Android requires user-driven re-pairing on restore. */
    private fun exportBluetoothDevices(context: Context): JSONArray {
        val result = JSONArray()
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return result
        val adapter = manager.adapter ?: return result
        @Suppress("MissingPermission")
        val devices = adapter.bondedDevices ?: emptySet()
        for (device in devices.sortedBy { it.name.orEmpty().lowercase() }) {
            @Suppress("MissingPermission")
            val name = device.name.orEmpty()
            @Suppress("MissingPermission")
            val address = device.address.orEmpty()
            @Suppress("MissingPermission")
            val type = device.type
            @Suppress("MissingPermission")
            val bondState = device.bondState
            result.put(JSONObject()
                .put("name", name)
                .put("address", address)
                .put("device_type", when (type) {
                    android.bluetooth.BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
                    android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE -> "low_energy"
                    android.bluetooth.BluetoothDevice.DEVICE_TYPE_DUAL -> "dual_mode"
                    else -> "unknown"
                })
                .put("bond_state", bondState))
        }
        return result
    }

    private fun exportSettings(context: Context): JSONArray {
        val result = JSONArray()
        val keys = listOf(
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
        for (key in keys) {
            val value = runCatching { Settings.System.getString(context.contentResolver, key) }.getOrNull()
            if (value != null) result.put(JSONObject().put("key", key).put("value", value))
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun exportApps(context: Context): JSONArray {
        val result = JSONArray()
        val pm = context.packageManager
        val applications = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        for (application in applications) {
            val packageName = application.packageName ?: continue
            try {
                val info = pm.getPackageInfo(packageName, 0)
                val systemApp = (application.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                val updatedSystemApp = (application.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val installer = runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        pm.getInstallSourceInfo(packageName).installingPackageName
                    } else {
                        pm.getInstallerPackageName(packageName)
                    }
                }.getOrNull()
                val label = runCatching { pm.getApplicationLabel(application).toString() }
                    .getOrDefault(packageName)
                result.put(JSONObject()
                    .put("package_name", packageName)
                    .put("version_name", info.versionName)
                    .put("version_code", if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
                    .put("label", label)
                    .put("system_app", systemApp)
                    .put("updated_system_app", updatedSystemApp)
                    .put("enabled", application.enabled)
                    .put("installer_package", installer ?: JSONObject.NULL)
                    .put("first_install_time", info.firstInstallTime)
                    .put("last_update_time", info.lastUpdateTime))
            } catch (_: PackageManager.NameNotFoundException) {
                // A package can disappear while the inventory is collected.
            } catch (_: SecurityException) {
                // Package visibility can be restricted by the Android build or distribution policy.
            }
        }
        return result
    }
}
