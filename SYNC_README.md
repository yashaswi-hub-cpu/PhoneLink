# PhoneLink 3.0 — hybrid local + remote storage with selective two-way sync

Built on top of your v2.1 code. Pairing (IP+PIN, then remembered phone), the allowed-phones list, Always / Until-I-stop
allow choices, history, offline folder copies, streaming, "Open with" and Shizuku are unchanged.

## What is real and what is not (read this first)

| Feature | Status |
|---|---|
| Selective sync (files + folders, unselected files never touched) | **Tested** (engine + real HTTP loopback, see TEST_REPORT.md) |
| New / modified / renamed / deleted detection | **Tested** |
| Conflicts: both copies kept on both phones, newer keeps the name | **Tested** |
| Offline queue, reconnect, "last successful sync" not faked | **Tested** |
| Resume of interrupted sync downloads and uploads | **Tested** |
| Deletions go to a trash (30 days); big delete batches wait for your approval | **Tested** |
| Missing local folder / unplugged SD card is an error, never a deletion | **Tested** |
| Server answers only local networks / hotspot / Tailscale addresses | **Address filter tested; the hook into the app's server is not compiled yet** |
| Android screens, service, background worker, server routes, Browser/Main changes | **Written, NOT compiled, NOT run on a phone.** The first GitHub build is the first compile. |
| Remote mode over Tailscale | **Written; never tested with real phones or a real Tailscale network** |
| Your own relay server | **Not built** (explained in REMOTE_OPTIONS.md) |
| Storage Access Framework tree sync | **Not built.** Local copies use the "All files access" you already grant, or the app's own folder if you do not grant it. |
| Instant sync when the other phone changes a file | **Not built.** The other phone's changes are found when this phone syncs (button, or every ~15 min). |
| Empty folders, Android/data, parallel sync streams, restoring from the *other* phone's trash in-app | **Not built** |

Nothing in the UI is a placeholder: every button calls real code, but the Android layer has not run yet.
If the GitHub build fails, paste the error and I will fix it.

## Install

1. Unzip `PhoneLink_v4.zip` over your PhoneLink repo folder (it contains the folder `PhoneLink/`), then in Termux:
   `git add -A && git commit -m "sync v3.0" && git push`
2. GitHub Actions builds the APK (`PhoneLink-apk` artifact). The unit tests run after the APK is built; the run turns red if a test fails, the APK is still uploaded.
3. Install the APK **on both phones** (same signing key, so it installs over the old app and keeps paired phones). The old version has no sync endpoints.
4. Keep the GitHub repo private: the signing password is in `app/build.gradle.kts`.

## Use

1. **A07** (host): open PhoneLink, allow storage, **Start sharing**.
2. **Old phone**: join the A07 hotspot, connect once with IP + PIN and keep *Remember this phone* ticked; tap Allow on the A07.
   Sync needs a remembered phone. A PIN-only connection cannot sync.
3. On the old phone, browse the A07: **long-press a folder** (or tap a file → *Sync (keep a copy)*, or *Sync this folder*).
4. Main screen → **Sync** → **Sync now**. Copies are in `PhoneLinkSync/<phone name>/` (**Local copies** button opens them, also offline).
5. Either phone can be the one that runs the sync; the phone that runs it must be able to reach the other.

Screen **Sync** shows: selected items, changes waiting to be sent, last successful sync, last try and why it failed, live progress,
conflicts, errors, deletions waiting for approval. Stop syncing something = *Selected items* → tap it (the local copy stays).

## Conflicts and deletions

* Both phones changed a file → same content: nothing. Different: the newer file keeps its name, the other is saved beside it as
  `name.sync-conflict-<date>-<phone>.ext` on both phones. Nothing is lost; delete the one you do not want.
* Deleted on one phone, changed on the other → the file comes back (a change beats a deletion).
* A deletion or a replaced file is moved to `.phonelink-trash/` on the other phone (kept 30 days) — never erased directly.
  On this phone, *Local copies* → *Recently deleted* → tap → *Restore*.
* More than max(5, a quarter of the selection) deletions in one run: held, shown in **Sync**, nothing happens until you approve.
* If the local folder is missing/unreadable, or the other phone's storage is not available, that selection reports an error and deletes nothing.
* If the sync state file is lost, the next run treats files as "new on both sides": identical ones are matched, different ones become conflicts. Nothing is deleted.

## Offline behaviour

* Files already on the phone always open (Local copies, no connection needed).
* Changes you make while disconnected are queued (they are simply detected on disk and listed under *Waiting changes*) and sent when the other phone is reachable. Partly sent files continue where they stopped.
* A phone with no connection cannot receive anything new, and live browsing of the other phone needs the other phone online with sharing ON. The app says "Other phone not reachable"; it never shows saved copies as live.

## Remote (phones in different places)

Needs the free Tailscale app on both phones — see REMOTE_OPTIONS.md. Then in **Sync → Remote address** enter the other phone's
Tailscale address. The app tries the same Wi-Fi/hotspot first, then the remote address. Pairing can also be done over Tailscale
(enter the 100.x address + PIN on the main screen). The old phone only needs Wi-Fi, no recharge. If the other phone is off, offline, has sharing OFF, or Tailscale is disconnected, the sync does not run and says so.

## Battery

* The sharing phone keeps its CPU/Wi-Fi locks while sharing is ON (unchanged from v2.1). Turn sharing OFF when you do not need it.
* Background sync: Android's minimum is every 15 min, only when you enable it, battery not low, no network scan (last known address and remote address only), stops after a quick check when the other phone does not answer. The background job has no "needs internet" condition on purpose: a hotspot without internet would otherwise never count as connected.
* Remote address on mobile data is off unless you tick *Allow auto-sync over the remote address on mobile data*.

## Security

* Sync endpoints require a paired phone's login token (HMAC challenge from v2.1), not the PIN.
* The server refuses requests from addresses that are not local/hotspot/Tailscale (public IPv6 from a mobile carrier gets nothing).
* Replaced/deleted files are never overwritten blind: the other phone checks "this file is still what you saw" before replacing it.
* On the hotspot the traffic is plain HTTP (as in v2.1, protected only by the hotspot's own Wi-Fi password). Over Tailscale it is inside a WireGuard tunnel. Known weakness inherited from v2.1: the PIN travels unencrypted on first pairing, so pair on your own hotspot or over Tailscale.

## External services, credentials, permissions

* Tailscale (optional, only for remote): free Personal plan, an account (Google/Microsoft/GitHub/Apple sign-in). Nothing else; no paid service is used.
* GitHub (already used) for the build. No API keys anywhere in the app. No IP address or PIN is hard-coded.
* Permissions: unchanged. Sync adds a foreground service of the type already declared (data sync) and WorkManager (Android adds its boot permission automatically).
