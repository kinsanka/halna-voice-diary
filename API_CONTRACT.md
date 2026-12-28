# Halna Voice Diary — Shared API Contract (v1)

Project root: `/home/netynee/.t3/projects/halna-voice-diary`
- Backend: `/home/netynee/.t3/projects/halna-voice-diary/backend` (Python FastAPI + Uvicorn + SQLite + DashScope `qwen-audio-3.1-captioner` + Obsidian Diary Sync)
- Android App: `/home/netynee/.t3/projects/halna-voice-diary/android` (Kotlin + Jetpack Compose + Google Material Design 3)

## 1. Server & Authentication
- Default bind: `0.0.0.0:8765`
- Env file: `/home/netynee/.config/halna-voice-diary.env` (also falls back to `/home/netynee/.hermes/.env` for `DASHSCOPE_API_KEY`)
  - `VOICE_DIARY_HOST=0.0.0.0`
  - `VOICE_DIARY_PORT=8765`
  - `VOICE_DIARY_TOKEN=<generated-random-hex-token>`
  - `DASHSCOPE_API_KEY=<optional-user-key>`
  - `QWEN_CAPTIONER_MODEL=qwen-audio-3.1-captioner`
  - `DASHSCOPE_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1`
  - `OBSIDIAN_VAULT_PATH=/home/netynee/Obsidian Vault`
- Auth header (required on all `/api/v1/*` endpoints EXCEPT `GET /api/v1/health`):
  - `Authorization: Bearer <VOICE_DIARY_TOKEN>`
  - Missing/invalid token returns `401 Unauthorized` with `{"detail": "Unauthorized"}`.

## 2. Recording Status Lifecycle
`status` enum:
- `"queued"`: Audio saved locally on server, waiting for background worker
- `"transcribing"`: Currently calling `qwen-audio-3.1-captioner`
- `"completed"`: Captioner succeeded (and Obsidian diary sync attempted)
- `"pending_key"`: Audio saved safely, waiting because `DASHSCOPE_API_KEY` is not yet configured
- `"failed"`: Transcription failed (see `error_message`; can be retried via `POST /api/v1/recordings/{id}/retry`)

## 3. Data Schema — `RecordingItem`
```json
{
  "id": "rec_20261207_185000_a1b2c3d4",
  "client_id": "android-uuid-v4",
  "started_at": "2026-12-07T18:50:00+08:00",
  "ended_at": "2026-12-07T18:52:00+08:00",
  "duration_ms": 120000,
  "file_size_bytes": 482910,
  "mime_type": "audio/mp4",
  "status": "completed",
  "model": "qwen-audio-3.1-captioner",
  "transcript": "完整转写文本...",
  "summary": "一句话核心摘要",
  "mood": "轻松 / 专注",
  "scene": "室内安静",
  "speakers": ["说话人1", "说话人2"],
  "segments": [
    {
      "start_sec": 0.0,
      "end_sec": 8.4,
      "speaker": "说话人1",
      "text": "突然想到可以给语音日记加个一键开关"
    }
  ],
  "diary_synced": true,
  "diary_paths": [
    "/home/netynee/Obsidian Vault/日志/2026/12/2026-12-07.md",
    "/home/netynee/Obsidian Vault/Halna/生活记录/日常记录/2026-12-07.md"
  ],
  "usage": {
    "prompt_tokens": 3000,
    "completion_tokens": 220
  },
  "error_message": null,
  "created_at": "2026-12-07T18:52:02+08:00",
  "updated_at": "2026-12-07T18:52:06+08:00"
}
```

## 4. Endpoints

### `GET /api/v1/health` (No auth required)
Returns `200 OK`:
```json
{
  "status": "ok",
  "version": "1.0.0",
  "captioner_configured": true,
  "model": "qwen-audio-3.1-captioner",
  "obsidian_vault_exists": true,
  "server_time": "2026-12-07T18:55:00+08:00"
}
```

### `POST /api/v1/recordings` (Auth required, `multipart/form-data`)
Form fields:
- `audio`: required binary file (`.m4a`, `.wav`, `.mp3`, `.ogg`, `.aac`, max 25 MB)
- `client_id`: optional string (if a recording with the same `client_id` already exists, return `200 OK` with that existing `RecordingItem` — idempotent retries!)
- `started_at`: required ISO-8601 string (e.g. `2026-12-07T18:50:00+08:00`)
- `ended_at`: required ISO-8601 string
- `duration_ms`: required integer >= 0
- `note`: optional short user note/tag string

Response: `201 Created` (or `200 OK` on idempotent `client_id` hit) with `RecordingItem`.

### `GET /api/v1/recordings` (Auth required)
Query params:
- `limit`: int (default 50, max 200)
- `offset`: int (default 0)
- `date`: optional `YYYY-MM-DD` (Asia/Shanghai date filter based on `started_at`)
- `status`: optional status filter

Response: `200 OK`:
```json
{
  "items": [ /* RecordingItem[] sorted by started_at DESC */ ],
  "total": 12
}
```

### `GET /api/v1/recordings/{id}` (Auth required)
Response: `200 OK` with `RecordingItem`, or `404 Not Found`.

### `GET /api/v1/recordings/{id}/audio` (Auth required)
Streams the stored audio file with `Content-Type` and `Accept-Ranges: bytes` support (`200`/`206`), or `404 Not Found`.

### `POST /api/v1/recordings/{id}/retry` (Auth required)
Re-queues transcription & Obsidian sync for a `failed`, `pending_key`, or unsynced recording.
Response: `200 OK` with updated `RecordingItem`.

### `DELETE /api/v1/recordings/{id}` (Auth required)
Deletes the recording row and stored audio file.
Response: `200 OK` with `{"deleted": true, "id": "..."}`.

## 5. Obsidian Diary Sync Specification
Timezone: `Asia/Shanghai` (UTC+8). Date `YYYY-MM-DD` comes from `started_at`.
Idempotency marker: `<!-- vd:<recording_id> -->` (if already present in a file, skip appending to prevent duplicates on retry).

1. **User's Daily Diary**: `/home/netynee/Obsidian Vault/日志/YYYY/MM/YYYY-MM-DD.md`
   - If the file does not exist, create parent dirs and initialize it from `/home/netynee/Obsidian Vault/模板/日记模板.md` replacing `{{date:YYYY-MM-DD dddd}}` (Chinese weekday e.g. `2026-12-07 星期一`) and `{{time:HH:mm}}`.
   - Append under a `## 🎙️ 语音时间轴` section (add the heading at the end of the file after the `contributionGraph` fence if not yet present):
     ```markdown
     ### HH:MM - HH:MM · <summary or 语音记录>
     > 情绪：<mood> ｜ 场景：<scene> ｜ 说话人：<speakers>

     <transcript or speaker-labeled lines>
     <!-- vd:<recording_id> -->
     ```
2. **Halna AI Living Record Diary**: `/home/netynee/Obsidian Vault/Halna/生活记录/日常记录/YYYY-MM-DD.md`
   - If the file does not exist, create `# YYYY-MM-DD\n\n`.
   - Append concise AI-friendly bullet so Halna (`halna_notes` / `qmd`) can recall it naturally:
     ```markdown
     - [语音日记 HH:MM] （<scene>/<mood>）<summary>：<compact transcript excerpt> <!-- vd:<recording_id> -->
     ```

## 6. Security & Data Encryption Requirements

### Key and envelope

- `VOICE_DIARY_ENC_KEY` is canonical **standard RFC 4648 Base64 with padding** (44 ASCII characters) encoding exactly 32 raw bytes. Use the decoded bytes directly as the wire AES key. `VOICE_DIARY_TOKEN` is a separate bearer credential.
- Every envelope is **raw binary** `nonce[12] || ciphertext[plaintext_length] || tag[16]`. Use a fresh 12-byte cryptographically random nonce for each encryption, including each response and each encrypted field. Use AES-256-GCM with a 128-bit tag. No version byte, nonce header, Base64 wrapper, or JSON wrapper is used for the binary envelope.
- On Android, use `Cipher.getInstance("AES/GCM/NoPadding")`, `SecretKeySpec(keyBytes, "AES")`, and `GCMParameterSpec(128, nonce)`. For nonempty AAD, call `updateAAD(aad)` before `doFinal`. Encryption produces `ciphertext || tag`. For decryption, split the first 12 bytes as the nonce and pass all remaining bytes to `doFinal`. Reject a failed tag check before consuming the plaintext.

### Upload

- Send `X-VD-Audio-Enc: aes-256-gcm` on `POST /api/v1/recordings`. The multipart `audio` part contains the raw envelope and its filename ends in the original audio extension, optionally followed by `.enc` (for example, `clip.m4a.enc`). The server derives the audio media type from the original extension. The audio AAD is the UTF-8 bytes of the multipart `client_id` exactly as sent, with no whitespace trimming or normalization. An absent or empty `client_id` uses zero bytes of AAD. The decrypted upload limit is 25 MiB (26,214,400 bytes).
- For an optional note on an encrypted upload, use multipart field `note_enc` in place of `note`. Its value is padded standard Base64 of another envelope whose plaintext is the UTF-8 note. Its AAD is the 14 ASCII bytes `vd-upload-note`, followed by one zero byte (`0x00`), followed by the same UTF-8 `client_id` bytes. Use a different random nonce. Cleartext `note` is accepted only on cleartext uploads. Each note is limited to 8,192 UTF-8 bytes.
- Multipart identifiers, timestamps, duration, and filename are cleartext. Use an opaque random client ID and a generic filename.

### Responses

- Send `X-VD-Accept-Enc: aes-256-gcm` on all authenticated requests. The server returns `X-VD-Body-Enc: aes-256-gcm`, `Content-Type: application/octet-stream`, and the raw envelope. Response AAD is empty (zero bytes). The decrypted response is UTF-8 JSON, except for a successful `/audio` response, where it is the original audio bytes and the original media type is in `X-VD-Audio-Type`.
- Encrypted audio is returned as a complete authenticated envelope with HTTP 200. The server ignores `Range` in this mode. With cleartext audio enabled, the audio endpoint supports single byte ranges (HTTP 206) and reports unsatisfiable ranges with HTTP 416.
- Negotiated API errors after successful authentication use the same encrypted JSON format. Health and authentication failures use cleartext JSON. Requests without an acceptable `X-VD-Accept-Enc` receive a cleartext negotiation error in encryption-required mode.
- `VOICE_DIARY_REQUIRE_ENC` defaults to `true`. With `false`, callers may omit the encryption headers to upload or retrieve cleartext. Always use HTTPS over untrusted networks. The envelope protects the encrypted content, while TLS also protects credentials, request metadata, and HTTP methods. Use `Cache-Control: no-store` for diary data.

### Local storage

- Android stores audio and sensitive cache in app-private `noBackupFilesDir` with `android:allowBackup="false"`, no exported content providers, and optionally `FLAG_SECURE` on sensitive screens. Protect locally stored credentials, the shared key, and cached content with a separate Android Keystore AES key.
- The server uses owner-only configuration and data permissions (`0600` files, `0700` data directories). Server audio and diary text fields use an AES-256-GCM storage key derived from the shared key for that purpose. Audio is decrypted in memory or in anonymous, short-lived files for conversion. The two Obsidian output files contain readable Markdown under the vault's own protections.

## On-demand phone refresh (v1.3.28)

Run `backend/.venv/bin/python backend/scripts/vd-refresh` on the host for an explicit request.
This command returns status and timestamps only. Re-read the requested fields from the
voice diary board after the command. An upload timestamp does not establish when a sensor
sample was taken. Use `heart_rate_measured_at` for the latest valid heart rate and
`sleep_started_at` / `sleep_ended_at` for the reported sleep window. These can be null or
retained from an earlier upload. The window does not establish a complete night of sleep.
Ordinary reads of the board and overview APIs never trigger collection.

The single-process server uses the existing authenticated, encrypted API under
`/api/v1/life/refresh`. The Android device requires HTTPS, encryption, the resident
service and separate opt-in. Changing the server or credentials revokes that opt-in.

- POST with `{"action":"refresh"}` joins one outstanding request. One listener can accept it
  within 3 seconds. The server waits up to 25 seconds for completion. Nothing is queued for later.
- GET `/wait` holds one request for up to 300 seconds, returning an opaque ticket or
  an empty string on idle timeout. A waiting connection does not read device data.
- POST `/finish` carries the ticket and status. Existing usage and life upload APIs carry
  data independently. No command arguments, recording controls or permission changes exist.
- `uploaded` means all three groups uploaded. `partial` means some did. `recent_request`
  means a request was coalesced within 60 seconds. `offline`, `unavailable`, `timeout` and
  CLI-only `backend_unavailable` do not confirm a refresh. Always check individual timestamps.
