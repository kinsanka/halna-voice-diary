# Halna Voice Diary security

## Android

Provision the bearer token and shared wire key over HTTPS or by another private channel. Use a separate AES-GCM key in Android Keystore to encrypt those values and locally stored audio and transcript data. Keep files in app-private `noBackupFilesDir`, set `android:allowBackup="false"`, exclude sensitive state from device transfers, and keep content providers private. `FLAG_SECURE` can prevent routine screenshots and recent-app previews. Keep secrets out of logs, crash reports, and preferences stored in readable form.

Use the binary format and AAD in Section 6 of the [API contract](../API_CONTRACT.md#6-security--data-encryption-requirements). Generate a new random nonce for every encryption. Verify the GCM tag before making plaintext available to playback, parsing, or UI code.

## Network and server

Encryption is required for uploads and authenticated responses by default. Keep HTTPS enabled when deploying behind a proxy or on any network where an observer matters. Application-layer encryption protects audio and diary content through a TLS-terminating proxy. A LAN connection using plain HTTP still exposes the bearer token, file and timing metadata, and request methods. Someone who obtains the bearer token can send authorized state-changing API requests. Provision `VOICE_DIARY_TOKEN` separately from `VOICE_DIARY_ENC_KEY`.

The API keeps multipart audio in memory up to 25 MiB and authenticates its envelope before saving anything. HKDF-SHA-256 with a 32-byte output, default zero salt, and info `halna-voice-diary/storage/v1` derives a separate at-rest AES key. Audio files and the SQLite private payload are each encrypted with independent random nonces and AAD scoped to their recording ID and purpose. SQLite keeps operational metadata such as IDs, timestamps, status, and paths in readable form. The service uses owner-only permissions on its data and configuration, and FFmpeg reads and writes anonymous, owner-only files that close on error or exit. Use encrypted disks or swap and include local backups in the same access policy. Preserve the wire key securely to retain access to existing data. Replacing it in the config requires migrating data encrypted with the prior key.

When captioning is enabled, the service sends the normalized audio to DashScope over HTTPS. The configured DashScope account and its retention settings govern that copy. The two Obsidian destinations contain readable Markdown for Obsidian and Halna indexing. Secure the vault and any plugins, sync services, and backups that can read it. Deleting a recording removes the server row and audio, while existing Markdown entries retain the diary history.
