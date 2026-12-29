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
    python fakecloud/two_phones.py               # emulators on 5580 and 5582

The simulator proves what the app sends and how it reacts. It does not prove how a real robot behaves.

    python fakecloud/pairing_phone.py [serial]   # pairing through Android's own Wi-Fi picker, with a VPN and Android 17's permission

`pairing_phone.py` needs the app built with `-PfakeCloud=127.0.0.1` and `:fakevpn` installed. Run it on Android 16 and 17: each blocks the hotspot in its own way.

The simulated robot hotspot needs `pip install cryptography`. Pairing against all five setup variants: `gradlew :core:test -Dfake=true`.

## Not verified on a real robot

- Pairing. The messages follow ECOVACS HOME 3.18.0; the emulator joins a real Wi-Fi network through Android, but the robot at the other end is simulated.
- Edge deep clean during a room or zone clean. The app turns it on and reads it back before starting; the firmware may still ignore it.
- Schedule edits, and renaming, splitting and merging rooms. Command shapes come from the official app's code for sibling models.
- Setting a new password. The real server accepts the form of all three requests and refuses made-up details; nobody has yet finished a reset with a real emailed code.
- Housekeeper, send to a spot, mop washing and drying, and the T20 history service.

## Not in the app

Password reset for accounts in China (they use text messages), sharing with another account, saved scenarios, several zones in one clean, camera and video, voice packs, manual firmware install,
deleting or renaming whole maps, Bluetooth pairing (Bluetooth models also offer the hotspot: spot-clean and RESET together).

This is an unofficial project. It is not affiliated with or endorsed by Ecovacs, and the product names belong to their owners. The robot pictures are original drawings; for other models the app shows the picture Ecovacs lists for them.

Hanken Grotesk is used under the [SIL Open Font License](docs/HankenGrotesk-OFL.txt).

Protocol knowledge comes from deebot-client, ecovacs-deebot.js and reading the official Android app. No official code is included. Licensed under GPL-3.
