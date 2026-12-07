# Network modes: security model

What is protected, against whom, and what is not.

## Phone to phone (host <-> remote client)
- TLS 1.3 (TLS 1.2 only on Android 9, which has no 1.3), mutual authentication, no certificate authority.
- Keys: EC P-256 made in the Android Keystore (secure hardware when the phone has it; the screen says which). The private key cannot be exported.
- **One phone at a time:** while a phone is paired the host makes no pairing codes and refuses any pairing, even with a valid code; the paired phone has to be revoked first. (Reinstalling LATAS on the remote phone makes a new key, so it needs a revoke and a new pairing.)
- **The owner of the host must accept:** a phone that presents a valid code is shown on the host (name and key fingerprint) and gets in only if the owner taps Accept within 60 seconds. A code that leaks (for example read by someone in a messenger) is therefore not enough, and a rejected or ignored code is used up.
- Pairing: code = address + SHA-256 of the host key + 128-bit secret (5 minutes, once). The client pins the host key from the code; the host stores the client key. Afterwards only paired keys get in; a key can be revoked and it is out at once.
- Protects against: someone reading the Wi-Fi traffic, someone pretending to be the host (wrong key: refused), someone pretending to be a client (no paired key: refused), replay of an old code (single use, expiry), guessing the code (128 bits + throttling).
- Does not protect against: someone who has the pairing code during its 5 minutes (so share it only with the phone you are pairing; a messenger app that you trust is fine, the code works once), malware on either phone, a stolen unlocked phone.

## API for computers
- Key of 256 random bits, stored encrypted, constant-time comparison, throttling per address, HTTPS by default (self-signed certificate; the computer trusts it by copying the PEM or by pinning the key).
- Plain HTTP is an explicit option with a warning: then anyone on the network can read the key and the text.
- Listens only on a private address of the Wi-Fi/VPN interface; refuses peers outside private ranges; refuses requests with `Origin` or with a `Host` that is not the phone (browser attacks, DNS rebinding); no CORS.
- Limits: header size and total header time (slowloris), body size (1 MB; a stranger on the pairing path gets 4 KB), message count, prompt size, output tokens, 8 connections, one generation at a time (a slow reader of a stream is cut after 10 s).
- Content rules apply on every route and look at everything the client sends, including the system prompt and made-up assistant turns (the usual way to steer a model);  the protection against sexual content involving minors is always on. Images are not accepted over the API.
- Slots: at most 16 connections and 6 per address, so a device on the network cannot use them all by opening silent sockets; the API key is kept in memory (the Keystore is not asked on every request).
- Logs: method, path and address only; never the key or the text.

## Tested and not tested
- Fuzzing of the HTTP and JSON parsers on the PC (50 000 random inputs: only the expected errors, no crash), very deep JSON, slow senders, oversized bodies, rebinding and browser headers, wrong/expired/reused/rejected pairing, revoked phones, TLS 1.2 refused, public peers refused.
- Not tested: the Keystore on real phones, the screens, long runs, battery behaviour.
- The model's *answers* are not scanned by the keyword filter on the API route (they are on the user side only); the safety clause in the system prompt is what constrains them, as in the other modes. A remote client trusts its host completely (the host writes what the chat shows).

## Known limits
- A self-signed certificate means each computer has to be told to trust it once (and again if the phone's IP changes, because the IP is in the certificate); the key pin does not change.
- The server binds to one address (Wi-Fi first). A phone on Wi-Fi and Tailscale at once serves on the Wi-Fi address only.
- Host names are not accepted in the `Host` header (only the phone's own IPs), which blocks DNS rebinding but also MagicDNS names.
- Not independently audited; tested on a PC (`tools/test_net_core.sh`), not yet on phones.
