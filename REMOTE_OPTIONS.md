# Remote access: options checked

Requirement: phones in different places, no shared Wi-Fi, no private-IP assumption, nothing open to the public internet,
old phone may be on Wi-Fi only, host must be online.

| Option | Works on Android? | Needs | Verdict |
|---|---|---|---|
| **Tailscale** (WireGuard + automatic NAT traversal, falls back to Tailscale relays) | Yes, official app, Android 8.0+ | Free account, app on both phones, VPN permission, both phones online, PhoneLink sharing ON on the host | **Chosen** |
| Plain WireGuard app | Yes | A server with a public IP as the hub (phones behind mobile-carrier NAT cannot accept connections) → a rented server | Rejected: costs money, you run a server |
| Own relay server (both phones connect out to it; encrypt end-to-end) | Possible | A server with a public address, TLS, my own tunnel protocol and its security review | Not built: untestable here, a lot of new security-critical code. Can be a later stage if you refuse Tailscale |
| Port forwarding / UPnP / dynamic DNS | No on mobile data (carrier NAT); on home Wi-Fi only | Router access | Rejected: also exposes the phone to the internet |
| Direct peer-to-peer hole punching | Sometimes | A signalling server, fails on many carrier networks | That is what Tailscale already does |

Facts checked: Tailscale's free Personal plan allows 6 users and unlimited user-owned devices; the Android client needs Android 8.0 or later.
Android allows only one VPN at a time: another VPN app on the same phone will switch Tailscale off.

## Setup (once)
1. Install Tailscale from Play Store on A07 and on the old phone; sign in with the same account on both.
2. On the A07 note its Tailscale address (100.x.y.z) shown in the Tailscale app.
3. Old phone: PhoneLink → Sync → *Remote address* → enter that address.
4. A07: PhoneLink → Start sharing (needed whenever you want remote access). Tailscale connected on both.
5. First pairing can be done from far away too: main screen, A07's 100.x address + the PIN, *Remember this phone*.

## What does not work, by design
* The A07 is off, offline, has sharing OFF or Tailscale disconnected → "not reachable", nothing syncs, no fake "connected".
* Both phones having internet is not enough; the other phone must also be running PhoneLink sharing.
* The old phone with no Wi-Fi and no data cannot receive anything; its queued changes wait.
