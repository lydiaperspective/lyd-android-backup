# Lyd Android Backup

A native Kotlin/Jetpack Compose Android backup utility for user-accessible device data.

## Current MVP

- Material 3 dark interface with independent category switches.
- Destination choices for phone storage, USB-C storage and network storage.
- Android Storage Access Framework file picker for choosing the final archive location.
- Partial backups continue when individual permissions are denied; inaccessible categories are recorded in the manifest.
- Password-protected archive with a versioned `manifest.json` inside an encrypted ZIP payload.
- AES-256-GCM authenticated encryption, using a fresh random salt and nonce per archive.
- PBKDF2-HMAC-SHA256 password-based key derivation (210,000 iterations).
- Contacts export to JSON (names, phone numbers, email addresses, structured name components, organization details, nicknames, postal addresses, birthdays/events, websites, relationships, SIP addresses, IM handles, notes and contact photos where exposed by the Android Contacts provider).
- Call-log export to JSON.
- Calendar event export including recurrence rules, attendees and reminders; restore inserts into a matching writable calendar when available (otherwise the first writable calendar) and skips matching events already present.
- SMS and MMS backup to JSON indexes with binary MMS parts preserved as ZIP entries, subject to Android default-SMS-role and provider availability.
- Photos and videos copied into the encrypted archive through MediaStore, subject to Android media permissions and Android's limited-photo selection mode. Individual media files larger than 1 GiB, or with an unknown reported size, are rejected to stay within the archive reader's per-entry verification limit. Actual streamed bytes are counted as well, with a 10 GiB aggregate limit per media category and a check that copied bytes match the provider's reported size.
- Audio files copied into the encrypted archive through MediaStore, subject to Android media permissions and the same 1 GiB per-file and 10 GiB aggregate safeguards.
- Documents and downloads copied recursively from a folder explicitly selected through Android's Storage Access Framework. Restore writes into a folder selected by the user, recreates subfolders, and gives conflicting filenames a restored suffix. Limits: 1 GB per file, 10 GB total, 100,000 files and 32 directory levels. Actual streamed bytes are bounded, and known provider-reported file sizes are checked against the copied byte count.
- Installed-app inventory covering user and system packages, with package name, version, label, enabled state, installer source and install/update timestamps. This is a reinstall reference only; Android does not permit silent app installation or third-party access to other apps’ private data. The broad package-visibility permission may be restricted by app-store distribution policies; sideloaded builds can use it for a fuller inventory. During restore preview, the inventory can be searched by app label or package name (up to 30 matches shown at once) and exported as a CSV reinstall checklist through the Android document picker. The CSV includes a Google Play listing URL for each package; apps distributed outside Google Play may not have a listing. Restore preview also provides a call-history CSV export with phone number, local date/time, timestamp, duration, call type and cached contact name. It also provides a contacts CSV export with display names, phone numbers and email addresses; multiple numbers or addresses are grouped into one cell per contact. Calendar events can also be exported to CSV with local start/end times, timestamps, time zone, location, description, recurrence rule and attendee email addresses. SMS messages can be exported separately with address, local date/time, timestamps, message type, read state and message body. MMS binary attachments are not included in the SMS CSV; they remain in the encrypted backup archive. A separate MMS index CSV export lists message dates, message box, read state, subject, content type, size, addresses, text parts and attachment names/types; binary attachment data remains in the encrypted archive. Documents and downloads have an index CSV with display names, relative paths, MIME types, sizes and archive paths. Supported device settings can also be exported to CSV with readable labels, Android setting keys and stored values. Photo/video and audio indexes can each be exported to CSV with display name, MIME type, byte size, MediaStore date-added timestamp, relative path and encrypted-archive path. The verified restore preview also offers a backup report CSV with the archive creation time, source device details and each category's status, record count and any reported error or limitation. A separate restore-session report CSV records each attempted restore category, timestamp, success/failure/partial status and the reported result or error; it is scoped to the currently inspected archive and resets when another archive is opened.
- Allowlisted system settings export and restore for font scale, brightness, rotation, screen timeout, time and date formats, and selected sound/haptic preferences. Restore requires the user to grant Android's special Modify System Settings access.
- Paired Bluetooth device inventory: backs up bonded device names, Bluetooth addresses, device type and bond state when Android grants Bluetooth Connect access. The restore preview can export a CSV pairing reference. Android does not expose a safe public API for silently re-pairing devices, so pairing must be completed manually in Android Settings; treat the CSV as sensitive because it contains device addresses.
- Per-category error reporting inside the archive manifest.
- Archive size is capped at 1 GiB of compressed ZIP payload during creation, matching the restore reader's 1 GiB decrypted-archive limit. If the cap is reached, the entire backup fails rather than producing a partial archive marked as successful.
- Archive verification: decrypts into private cache storage, checks the AES-GCM authentication tag, validates the format/version, rejects duplicate or unsafe ZIP paths, limits archive entry counts and declared/actual uncompressed size, reads every ZIP entry to verify its content and CRC, and reads the manifest and data indexes before enabling restore. The restore preview displays the archive creation time and source device/Android version.
- Contacts restore with a preview and explicit user confirmation; requires Contacts write permission.
- Calendar restore with explicit user confirmation; requires Calendar write permission and a writable calendar on the destination device. Events are mapped to a matching account/calendar when available, otherwise to the first writable calendar. Matching title/start-time events in that calendar are skipped.
- Call-log restore with explicit confirmation; requires Call Log write permission, skips matching number/date/duration/type records already present, and is subject to Android/provider restrictions.
- Photos, videos and audio restore from the authenticated archive into new `Pictures/Lyd Backup`, `Movies/Lyd Backup` and `Music/Lyd Backup` media folders. Existing files are not overwritten.

## Backup destinations

- **Internal storage:** Choose a folder on the phone in the Android system file picker.
- **USB-C storage:** Connect a USB drive, then choose it in the same picker.
- **SMB/NAS:** Choose an SMB share exposed by an installed Android Storage Access Framework document provider. The same provider can be used when selecting the documents source or restore destination folder. Android does not include a universal SMB document provider, so the availability and authentication UI depend on the provider/file-picker installed on the device. The app writes the archive through the provider's document URI and does not store NAS passwords.

The destination labels guide the user, while the system picker grants access to the actual location. For SMB, install or enable a file provider that exposes the NAS share as a document location.

## Build

Open the project root in Android Studio with the Android SDK Platform 36 and Android SDK Build-Tools 36.0.0 installed, allow Gradle sync, then run the `app` configuration on a device. The app compiles and targets Android 16 (API 36). CI builds the debug APK using Gradle 8.13; device-level restore testing is still required.

## Important platform limitations

This is not a complete device image and cannot clone every part of Android:

- A normal third-party app cannot read or restore other apps' private databases or internal app data.
- RCS messages are not exposed through a general public Android backup API. Google Messages controls its RCS implementation and storage.
- Contacts restore supports names, phone numbers, email addresses and common additional contact data rows including structured name components, organizations, nicknames, postal addresses, birthdays/events, websites, relationships, SIP addresses, IM handles, notes and contact photos (up to 20 MB each). Unsupported/custom provider-specific data types are skipped. It adds contacts as new local records, skips likely duplicates when the display name and a phone number or email address match, and does not merge or overwrite existing contacts. Name-only matches are not treated as duplicates.
- SMS and MMS backup/restore are implemented for messages already available in Android's telephony provider. MMS includes addresses and text/binary parts. Lyd requests Android's default SMS role before requesting SMS access or writing restored messages. Android requires the user to approve the role request; after the operation, Lyd opens Default apps so the user can select the previously active messaging app. Ordinary apps cannot silently switch the role back. Incoming SMS received while Lyd temporarily holds the role is added to the SMS provider. Incoming MMS payloads are retained privately, included in encrypted backups, and restored to private recovery storage; they are not decoded/imported into the MMS provider or displayed in the messaging inbox, so do not rely on Lyd as a full-time messaging app yet. RCS remains unavailable through the general Android APIs. Call-log restore depends on Android granting call-log write access and skips records matching number, date, duration and call type. Media restore creates new library entries and does not overwrite existing files.
- Installed-app export currently records launcher-visible app metadata only. It does not yet package APKs or app data.
- RCS backup/restore, scheduled backups and incremental backups are not implemented yet. Calendar provider behavior and recurrence/attendee synchronization should be validated on-device.
- Android restricts SMS and call-log permissions and their distribution. Permission prompts may be unavailable or denied depending on device, installer and distribution channel.

The app must report inaccessible categories rather than imply that a backup is complete. Always verify an archive before relying on it as the only copy of important data.


## Encrypted archive format

New `.lydbackup` files begin with the 8-byte `LYDBKUP1` marker, followed by a 16-byte random salt and 12-byte AES-GCM nonce. The remaining bytes are the authenticated encrypted ZIP payload. A password of at least 12 characters is required. The password is not stored in the archive and cannot be recovered; losing it means losing access to that backup. Keep a second copy of important archives and test recovery before relying on them.
