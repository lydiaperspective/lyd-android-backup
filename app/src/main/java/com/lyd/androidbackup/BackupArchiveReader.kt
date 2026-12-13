package com.lyd.androidbackup

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.CallLog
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
    val sms: JSONArray,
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
                val manifestEntry = zip.getEntry("manifest.json")
                    ?: throw IOException("The archive is missing manifest.json.")
                val manifest = JSONObject(readUtf8Bounded(zip, manifestEntry, "manifest.json"))
                if (manifest.optString("format") != "lydbackup" || manifest.optInt("format_version") != 1) {
                    throw IOException("This backup format version is not supported.")
                }
                val contacts = readArray(zip, "contacts.json")
                val callLogs = readArray(zip, "call-logs.json")
                val sms = readArray(zip, "sms.json")
                val media = mapOf(
                    "photos" to readArray(zip, "photos-index.json").length(),
                    "audio" to readArray(zip, "audio-index.json").length()
                )
                return ArchiveInspection(decrypted, manifest, contacts, callLogs, sms, media)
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
    fun restore(context: Context, contacts: JSONArray): Int {
        val resolver = context.contentResolver
        var restored = 0
        for (index in 0 until contacts.length()) {
            val contact = contacts.optJSONObject(index) ?: continue
            val operations = ArrayList<ContentProviderOperation>()
            val rawContactIndex = operations.size
            operations += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                .build()

            val displayName = contact.optString("display_name").takeIf { it.isNotBlank() && it != "null" }
            if (displayName != null) {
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
            resolver.applyBatch(ContactsContract.AUTHORITY, operations)
            restored++
        }
        return restored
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
