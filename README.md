# Floorplan

An Android app for the DEEBOT T20 Omni and OZMO 920. It signs in to an Ecovacs account and talks to Ecovacs directly; nothing else has to run.

Several accounts can be signed in at once as profiles. Each keeps its own connection, so switching is instant and alerts arrive for all of them.

- `core/` Ecovacs protocol, reconnection and map decoding (plain Kotlin)
- `app/` screens, encrypted login storage, notifications
- `fakecloud/` simulated Ecovacs cloud and the emulator tests

## Build

Set `JAVA_HOME` to Android Studio's `jbr` folder.

    gradlew :app:assembleRelease                 # real Ecovacs cloud
    gradlew :app:assembleDebug -PfakeCloud       # emulator build that uses fakecloud/

Release builds are signed with your local Android debug key, for personal sideloading only.

## Test

    gradlew :core:test                           # add -Dlive=true to contact the real servers
    python fakecloud/server.py                   # leave running
    python fakecloud/acceptance.py               # emulator on port 5580, debug build installed
    python fakecloud/app_update.py               # the app updating itself; see the top of the file
    python fakecloud/two_phones.py               # emulators on 5580 and 5582

The simulator proves what the app sends and how it reacts. It does not prove how a real robot behaves.

    python fakecloud/pairing_phone.py [serial]   # pairing through Android's own Wi-Fi picker, with a VPN and Android 17's permission

`pairing_phone.py` needs the app built with `-PfakeCloud=127.0.0.1` and `:fakevpn` installed. Run it on Android 16 and 17: each blocks the hotspot in its own way.

The simulated robot hotspot needs `pip install cryptography`. Pairing against all five setup variants: `gradlew :core:test -Dfake=true`.

## Debugging mode

Settings (the gear), then **Debugging mode**. While it is on, Floorplan records every question and answer, live updates, commands other apps send to the robots, what was tapped to start or change something, connection changes and crashes. **Share the record** puts the current state of every robot on top. Passwords, tokens, emails, ids, Wi-Fi details and map drawings never reach the file.

With USB debugging on, a computer can read it as it grows: `adb pull /sdcard/Android/data/app.floorplan/files/debug`.

## Publish an update

Installed apps look at this repository's latest GitHub release, twice a day at most, and offer it when its tag is a higher version than their own.

1. Raise `versionCode` and `versionName` in `app/build.gradle.kts` and build the release APK.
2. Create a GitHub release tagged `v<versionName>` with the APK attached. Its description is shown in the app. Drafts and pre-releases are ignored.

Every release must be signed with the same key. Android refuses the update otherwise, so keep a backup of `~/.android/debug.keystore`.

## Not verified on a real robot

- Pairing. The messages follow ECOVACS HOME 3.18.0; the emulator joins a real Wi-Fi network through Android, but the robot at the other end is simulated.
- Edge deep clean during a room or zone clean. The app turns it on and reads it back before starting; the firmware may still ignore it.
- Whether a schedule made here runs. Adding, moving and deleting one was confirmed on a T20 Omni, and ECOVACS HOME lists it too.
- Renaming, splitting and merging rooms. Command shapes come from the official app's code for sibling models.
- Scenarios on a T20 Omni: it answers none of the known ways to list them, and schedules them as `sceneClean`, not `qcClean`.
- Setting a new password. The real server accepts the form of all three requests and refuses made-up details; nobody has yet finished a reset with a real emailed code.
- Scenarios, several zones in one clean, settings per room, carpets, hot-water washing, voices and firmware updates. The messages follow the official app and the open-source libraries.
- Housekeeper, send to a spot, mop washing and drying, and the T20 history service.

## Not in the app

Password reset for accounts in China (they use text messages), sharing with another account, creating or editing scenarios (make them in ECOVACS HOME; they show up here), camera and video (neither the T20 Omni nor the OZMO 920 has a camera),
Bluetooth pairing (Bluetooth models also offer the hotspot: spot-clean and RESET together).

This is an unofficial project. It is not affiliated with or endorsed by Ecovacs, and the product names belong to their owners. The app shows the picture Ecovacs lists for each robot, downloaded from Ecovacs. The drawings included here are original and stand in when that fails.

Hanken Grotesk is used under the [SIL Open Font License](docs/HankenGrotesk-OFL.txt).

Protocol knowledge comes from deebot-client, ecovacs-deebot.js and reading the official Android app. No official code is included. Licensed under GPL-3.
