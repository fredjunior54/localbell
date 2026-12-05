# LocalBell TLS Session Protocol

Android listens on IPv4 (default port `19420`) and Linux initiates and maintains the connection. The old HTTPS transport is not supported. Update both apps and pair again when migrating.

## Framing and identity

Inside TLS, each frame starts with a four-byte unsigned big-endian payload length, followed by exactly that many bytes. The length excludes the header and must be between 1 and 32,768 bytes inclusive. Session messages are UTF-8 JSON objects. The framing layer does not interpret the payload. Receivers reject invalid lengths before allocation; end of stream between frames is a normal disconnect, but a partial header or payload is a protocol failure. After an error or timeout, close the connection rather than try to resynchronize. Use one writer per connection so concurrent messages cannot interleave. The shared byte-level fixture is `tests/fixtures/session-frames.hex`.

The reverse transport uses TLS 1.3 with ALPN `localbell/1`. Android generates an EC P-256 server identity in Android Keystore. An enrolled Linux client verifies the SHA-256 digest of the exact TLS leaf and checks the TLS handshake signature; a valid TLS session alone does not authorize notification delivery. The listener permits RFC 1918, IPv4 link-local, and `100.64.0.0/10` peers before TLS.

For enrollment, the desktop commits to its 32-byte challenge before receiving the phone's nonce. All transcript fields below are raw 32-byte values; `leaf` is the SHA-256 digest of the actual phone TLS leaf, and `code`, `nonce`, and `challenge` are fresh random values. `||` means byte concatenation and `NUL` means one zero byte.

- Commitment: `SHA-256(ASCII("localbell-session-commit-v1") || NUL || leaf || code || challenge)`.
- Comparison digest: `SHA-256(ASCII("localbell-session-compare-v1") || NUL || leaf || code || nonce || challenge)`.

Interpret the first four comparison bytes as an unsigned big-endian number, reduce it modulo 1,000,000, and display it as six decimal digits. Keep the connection in enrollment mode until the commitment is verified and both users explicitly confirm. An enrollment connection must not receive notifications or an existing saved credential.

Each session object has integer `v: 1` and string `type`. Enrollment and authenticated delivery use separate TLS connections:

Both displays show the comparison before the phone confirms the match. Linux waits up to 90 seconds for `pair_approved` after displaying the comparison; Android allows up to 80 seconds for its local decision. Once the user confirms on Android, its 30-second final approval window begins. Linux enables **Yes** and **No** only after receiving `pair_approved` and bounds its own decision to 30 seconds. Android rejects finalization after its deadline or after cancellation; the peers do not exchange clock values.

| Step | Desktop → Android | Android → Desktop |
| --- | --- | --- |
| Start enrollment | `pair_start` with `code`, `commitment` | `pair_nonce` with `nonce` |
| Verify comparison | `pair_reveal` with `challenge` | `pair_approved` after local confirmation |
| Persist new credential | `pair_finish` with a new `token`, after desktop confirmation | `paired` after writing the token digest |
| Reconnect with the saved certificate pin | `authenticate` with `token` | `authenticated` or `rejected` |
| Publish desktop readiness | `readiness` with boolean `ready` | — |
| Check idle session | `pong` | `ping`, optionally with `last_check` |
| Deliver or dismiss | `ack` with the same `id` and boolean `accepted` | `notification` with `id` and `payload`, or `dismiss` with `id` and `key` |
| Revoke | — | `revoked`, then close |

The binary fields in enrollment and authentication use 64 lowercase hex characters. Linux records the new leaf pin and token before sending `pair_finish`. Android records the token digest before returning `paired` and does not overwrite an existing enrollment. A rejected enrollment can return `rejected` at any step. Request IDs start at 1 and increase within a session, up to `2^63-1`. The desktop must not acknowledge a repeated or decreasing ID as accepted. Notification payloads contain `key`, `app_name`, `title`, `message`, `urgency` (0–2), `timeout_ms` (`-1`, `0`, or a positive number), and optional artwork fields described below. Android emits normal urgency (`1`) and desktop-default expiration (`-1`) for both forwarded and test notifications. Linux acknowledges only D-Bus acceptance, not banner display. Android does not replay notifications across sessions. Android unpair removes the token digest and closes the active session; the former token is rejected on reconnect. Do not log frame contents or pairing transcripts.

## Notification artwork

`icon_rgba` carries app identity (launcher artwork, falling back to the notification's small icon). Optional `large_icon` carries only the contextual large icon supplied by the Android app. Each is standard base64 of 48×48 straight-alpha RGBA bytes in row order, with transparent padding to preserve proportions. Android omits missing or identical contextual artwork and prioritizes app artwork when both icons would exceed the 32 KiB frame budget. Optional artwork never displaces notification text.

The desktop sets D-Bus `Notify.app_icon` to a local `file://` URI for the app artwork, or uses a themed fallback. Only a distinct, valid contextual image becomes the `image-data` hint (`iiibiiay`: 48×48, rowstride 192, alpha true, eight bits per sample, four channels).

The protocol remains `localbell/1`: older desktops ignore `large_icon` and show the legacy artwork as before. New desktops interpret an older phone's single `icon_rgba` as app artwork; that payload did not distinguish app and contextual images.

## Idle session checks

After authentication and readiness, Android sends `ping` after one second without a delivery or heartbeat exchange, and requires `pong` within three seconds. Only one exchange is in flight. Delivery retains its eight-second acknowledgment deadline. An idle session that goes silent normally closes within about four seconds while Android can run; a received EOF or reset closes it immediately. No probes run before authentication or while waiting for a desktop. Neither the desktop nor Android uses a second connection.

The first ping has no metrics. A later ping can include `last_check: {"count": 1, "rtt_ms": 18}`, where `count` is the completed heartbeat count and `rtt_ms` is Android's monotonic round-trip measurement in whole milliseconds. The desktop displays the sample after sending `pong`; Android displays it after receiving that pong. Both show the last shared sample, not the exchange currently in flight. Samples reset on reconnect. Missing, invalid, or stale metrics do not invalidate a ping. Older desktops still answer the same pong, and newer desktops do not require older phones to probe.

Fully idle authenticated sessions send up to about 60 small exchanges per minute. This may wake the CPU or radio; the protocol does not acquire a wake lock or guarantee deadlines during deep sleep.
