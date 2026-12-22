# Connector wire protocol (v1)

Local network only. One transfer per TCP connection. Phone → Mac on the Mac's port; Mac → phone on the phone's.

## Ports / discovery
- TCP `53117` — transfer server on the Mac.
- TCP `53119` — transfer server on the phone (while its Bridge service runs).
- UDP `53118` — Mac broadcasts a beacon every 3 s while receiving is On:
  `{"app":"connector","id":"<macId>","port":53117}`
- Bonjour service type `_connector._tcp` (also advertised by the Mac).
- Phone tries, in order: last working host → hosts from the QR code → Bonjour / beacon.

## Pairing QR (shown by the Mac)
```json
{"app":"connector","v":1,"id":"<macId>","name":"<Mac name>","port":53117,
 "hosts":["192.168.1.5"],"key":"<base64 32-byte AES key>"}
```
The key never travels over the network. Possessing it is what makes a phone "paired".

## Handshake
Mac sends on accept (plaintext, 21 bytes): `"CNCT"` | `0x01` (version) | `challenge` (16 random bytes).

## Encrypted frame
`len` (u32 big-endian, bytes that follow) | `nonce` (12) | `ciphertext` | `tag` (16)

AES-256-GCM. AAD = `"CNCT"` | `0x01` | `dir` | `seq` (u64 BE) | `challenge`
- `dir` = `0x00` phone→Mac, `0x01` Mac→phone
- `seq` starts at 0 per direction and increments per frame

The challenge + seq in the AAD stop replay, reordering and truncation of frames.
Max frame length: 1 MiB.

## Messages
1. Phone frame 0 — header JSON:
   `{"type":"ping"|"pair"|"screenshot"|"file"|"text","name":"x.png","size":1234,"device":"Pixel 8","rport":53119,"text":"..."}`
   `rport` = port the phone accepts files on. The Mac remembers it with the address the (authenticated)
   connection came from; that is where Mac → phone transfers go.
2. For `screenshot`/`file`: data frames (≤ 256 KiB plaintext each) until `size` bytes sent.
   `text` is header-only (payload inline in `text`, no data frames); the header still fits in one 1 MiB frame.
3. Mac frame 0 — reply JSON: `{"ok":true,"mac":"<Mac name>","saved":"x.png"}` or `{"ok":false,"error":"..."}`

Mac saves screenshots to `~/Desktop/Bridge/Screenshots`, everything else to `~/Desktop/Bridge/Files`.

## Mac → phone
Same handshake and frames with the roles swapped: the Mac connects to the phone's `rport`, the phone sends
the hello + challenge, and `dir` keeps its physical meaning (Mac→phone frames use `0x01`, phone→Mac `0x00`).
1. Mac frame 0 — header JSON: `{"type":"file"|"text","name":"app.apk","size":1234,"device":"<Mac name>","text":"..."}`
2. For `file`: data frames (≤ 256 KiB plaintext each) until `size` bytes sent.
   `text` is header-only (no data frames). The phone writes it to the Android clipboard and shows a notification.
3. Phone frame 0 — reply JSON: `{"ok":true,"saved":"app.apk"}` or `{"ok":false,"error":"..."}` (`saved` is the first
   ~40 chars of the text for `text` sends, for the Mac's confirmation toast).

The phone saves any file type to `Downloads/Bridge` (MediaStore renames on name clashes).
