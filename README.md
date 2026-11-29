# ShTalk — native Android dialer

Native Kotlin dialer styled after Samsung One UI, with system SIM calling, on-demand Linphone SIP calling, an in-app SMS composer, call recordings, and Android Keystore protected credentials.

## Build

- Android Studio / Gradle 9.6, JDK 17, Android SDK Platform 35, AGP 8.7.3, Kotlin 2.1.20.
- Current version: **1.6.1 (versionCode 56)**.
- Debug build for the attached ARM64 device: `:app:assembleDebug`.
- Non-debuggable APK for distribution: `:app:assembleRelease`.
- The release build signs with the existing ShTalk signer (`decc6b2f833e2957725011ea565a8832b78a2d8b5f64cc599a766c43ed78126a`) so installed users keep update compatibility. To use a production upload key, set `SHTALK_RELEASE_KEYSTORE`, `SHTALK_RELEASE_STORE_PASSWORD`, `SHTALK_RELEASE_KEY_ALIAS` and `SHTALK_RELEASE_KEY_PASSWORD` before building.

## Features in this build

- Keypad, contacts, call-log/recording screens, T9 matching, row swipe-to-call, Samsung-style reveal animation and inline search. Recents shows the full call history — no 100-row or 12-per-day cap — while repeated calls on the same number/day stay compact with a count.
- Call links: ShTalk is a `tel:`/`sip:`/`sips:` handler in Android's link chooser. Opening a link shows the same **Call via SIM / Call via SIP** choices as the dial button, so a SIM call is one tap away and SIP is available too. The app menu also has **Open call link** for pasting a link.
- SIM calls use `ACTION_CALL` with `CALL_PHONE`; the device's default Phone app owns the carrier call flow.
- Linphone Android SDK 5.4.129. SIP connects only while an outgoing SIP call is active: no idle registration, so the provider can forward incoming calls to the mobile number. Account teardown cannot cancel a redial.
- In-call UI shows the call balance plus estimated remaining talk time at **৳0.40/min**. SMS balance and the **৳0.45/SMS** estimate stay in the SMS composer.
- Bluetooth headset audio retries until Samsung exposes the SCO sink, including when the headset connects mid-call; the original Mute · Keypad · Speaker / Hold · Bluetooth · Record controls are unchanged. Once a headset owns the call, proximity no longer pulls audio back to the handset.
- SIP notification uses Android's CallStyle so the One UI pill behaves as a call, not a music player. The panel has exactly three Samsung-style controls — End (red), Mute, Speaker — with icon and label, and the row is posted only once, so One UI cannot collapse it mid-call. There is no notification chronometer or re-post; the in-call screen owns the live timer. There is no heads-up popup. SIP call/end haptics are stronger.
- SIP password, 09644 API key and 09644 secret are encrypted with AES/GCM in Android Keystore. Fields are masked after save.
- In-app SMS composer for `09644` (SYSSMS) and `09639` (Anbernet). `Message` quick actions never open the system Messages app. SMS balance uses the provider balance API, not the SIP panel.
- All provider credentials go only to allowlisted HTTPS hosts; no cleartext network exceptions remain. SYSSMS `ACCEPTD` is treated as success and `REJECTD`/`statusCode 109` as a real error.
- SMS delivery bubbles show `Sending…` → `Sent ✓ · ID · time` or `Failed: reason`. Threads are keyed canonically so `01…`, `+88017…` and `88017…` share one history.
- Update manifest is `https://amader-net.com/static/downloads/shtalk/update.json`. In-app automatic checking is disabled in offline/debug builds.

## Release pipeline

1. Build `:app:assembleRelease` and copy the APK to `release/staging/shtalk-<version>.apk`.
2. Update `release/staging/update.json` with versionCode, versionName, APK URL, notes and SHA-256.
3. Run `release/verify_public_release.ps1` and `release/publish_shtalk.ps1` from an administrator PowerShell.
4. `publish_shtalk.ps1` now derives the APK name from the manifest and refuses to publish if Gradle version, APK badging, SHA-256, debuggable flag or signer SHA-256 disagree.

## Remaining limits

- Incoming SIP calls are not supported; the engine rejects them immediately.
- SMS delivery reports are provider status based; there is no DLR callback/long-polling yet. Ambiguous Anbernet timeouts are reported as "check SMS log before retrying" and never auto-retried.
- Spam/block screening is not implemented.
- A production upload keystore is still optional; set the four environment variables above before a store release.
- Review the Linphone SDK license/notices before distributing the APK, and ask for consent before recording calls.
