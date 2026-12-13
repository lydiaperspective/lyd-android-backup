# Lyd Android Backup

A native Kotlin/Jetpack Compose Android backup utility.

## Goals

- Configurable backup categories with individual switches.
- User-controlled backup destination through Android's Storage Access Framework.
- Portable, versioned backup archives.
- Contact, call-log, SMS and installed-app inventory export where Android grants access.
- Selective restore with explicit confirmation and platform permission/role handling.
- Encryption and archive integrity verification.

## Android platform limitations

This application cannot promise a complete clone of a phone. Android isolates app-private data; a normal third-party app cannot read or restore another app's private databases or internal files. Installed-app inventory and accessible APK artifacts are not equivalent to app-data backups.

RCS messages are not available through a general public Android API. Google Messages owns its RCS implementation and storage. SMS restore requires the app to hold the default SMS role; other restricted permissions and distribution policies may also apply.

Contacts and call-log access require runtime permissions. Access to SMS and call logs can be subject to Android restricted-permission and distribution rules. The app must report unavailable categories rather than silently skipping them.

## Build

Open this project in Android Studio with Android SDK 37 installed, allow Gradle sync, then run the `app` configuration on a device.

## Current implementation status

This repository was empty when initialized. The first project scaffold is being developed incrementally; backup and restore support must be tested on the target Pixel/Android build before being treated as production-ready.
