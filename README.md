# ShTalk

<p align="center">
  <img src="https://img.shields.io/badge/Android-35-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Android 35">
  <img src="https://img.shields.io/badge/Kotlin-2.1.20-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white" alt="Kotlin">
  <img src="https://img.shields.io/github/v/release/Sh-Abir/shtalk?style=for-the-badge&label=Latest%20release" alt="Latest release">
</p>

<h3 align="center">A powerful Android dialer for SIM, SIP, SMS, contacts, recordings, and more.</h3>

<p align="center">
  Samsung One UI-inspired design · Native Kotlin · Offline-first local UI · Secure credentials
</p>

<p align="center">
  <a href="https://github.com/Sh-Abir/shtalk/releases/latest">
    <img src="https://img.shields.io/badge/Download%20latest%20APK-1.6.4-0A84FF?style=for-the-badge&logo=android&logoColor=white" alt="Download latest APK">
  </a>
  <a href="https://www.facebook.com/shabirbanik">
    <img src="https://img.shields.io/badge/Facebook-Sh%20Abir%20Banik-1877F2?style=for-the-badge&logo=facebook&logoColor=white" alt="Facebook profile">
  </a>
</p>

## Download

### [⬇️ Download ShTalk 1.6.4 APK](https://github.com/Sh-Abir/shtalk/releases/latest/download/app-release.apk)

Or open the [latest GitHub release](https://github.com/Sh-Abir/shtalk/releases/latest).

> Install only on devices you trust. Android may ask permission for calls, contacts, microphone, Bluetooth, and notifications.

## Main features

- SIM and SIP calling in one dialer.
- Samsung-style call history and expanded call cards.
- SIP call recording with playback, seek, share, rename, and delete.
- SMS inbox, conversation threads, balance display, retry handling, templates, and scheduled SMS.
- Contacts, favorites, speed dial, duplicate review, caller photos, and contact actions.
- SIP quality monitor with RTT, jitter, packet loss, and registration diagnostics.
- Wi‑Fi/mobile SIP auto-optimizer.
- Dark mode, haptic controls, one-hand mode, smooth tab switching, and search history.
- Secure settings backup export and crash-log viewer.

## All features

### Calling

- SIM calls through Android `ACTION_CALL`.
- SIP calls through Linphone SDK.
- One-tap redial.
- Call hold and resume.
- In-call keypad and DTMF.
- Mute, speaker, Bluetooth, and audio routing controls.
- Call timer, network status, cost, and balance display.
- SIP quality monitor: RTT, packet loss, jitter, and quality level.
- SIP registration diagnostics.
- Wi‑Fi/mobile route selection before each SIP call.
- Default dialer compatibility check.
- `tel:`, `sip:`, and `sips:` call-link handling.
- Recent-call swipe actions and quick callback.

### Contacts

- Google/Android Contacts provider integration.
- Contact search and T9 matching.
- Favorites and speed dial.
- Duplicate-contact review.
- Contact groups through Android Contacts.
- Caller photo and full-screen caller card.
- Contact-specific ringtone.
- Per-contact auto-record setting.
- Contact SMS shortcut.
- Recent-contact quick actions.

### SMS

- SMS conversation inbox.
- Canonical number-based threads.
- Sent, failed, and retry states.
- Provider delivery status display.
- SMS balance and cost estimate.
- SMS templates.
- Scheduled SMS with alarm and boot recovery.
- Bounded retry and duplicate-send protection.
- Offline-safe local conversation state.

### Recordings

- Automatic SIP recording.
- Manual recording control.
- Per-contact recording override.
- Recording search.
- Samsung-style call-history recording shortcut.
- Playback timeline and seeking.
- Duration and file-size display.
- Rename, share, delete, and undo delete.
- External recording-folder import/export.

### Personalization and safety

- Dark mode.
- One-hand mode.
- Haptic feedback controls.
- Search-history storage and clearing.
- Settings backup export.
- Internal crash-log capture and sharing.
- Android Keystore-protected SIP and SMS secrets.
- Allowlisted HTTPS provider communication.

## Screenshots

Screenshots can be added here later:

```text
docs/screenshots/
```

## Build from source

Requirements:

- Android Studio
- JDK 17
- Android SDK Platform 35
- Gradle 9.6
- Android Gradle Plugin 8.7.3
- Kotlin 2.1.20

```bash
./gradlew :app:assembleRelease
```

Windows:

```powershell
.\gradlew.bat :app:assembleRelease
```

APK output:

```text
app/build/outputs/apk/release/app-release.apk
```

## Release pipeline

1. Run `:app:assembleRelease`.
2. Copy APK to `release/staging/`.
3. Update `release/staging/update.json`.
4. Run `release/verify_public_release.ps1`.
5. Run `release/publish_shtalk.ps1`.

## Developer

### Sh Abir Banik

- Facebook: [facebook.com/shabirbanik](https://www.facebook.com/shabirbanik)
- GitHub: [github.com/Sh-Abir](https://github.com/Sh-Abir)

## Known limits

- Incoming SIP calls are not supported.
- SMS delivery status depends on provider responses.
- Real SIP and SMS delivery require valid provider credentials.
- Contact groups are managed by Android Contacts.
- Recording calls may require consent under local law.

## License and notices

Review Linphone SDK license and third-party notices before redistribution.
