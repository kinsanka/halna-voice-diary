import base64
import json
import os
import sqlite3
import stat
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace

import httpx
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from fastapi.testclient import TestClient

from voice_diary.api import MAX_AUDIO, create_app
from voice_diary.captioner import Captioner

URL = "/api/v1/recordings"
ALGORITHM = "aes-256-gcm"
START = "2026-12-07T18:50:00+08:00"
END = "2026-12-07T18:52:00+08:00"


def header(settings, encrypted=True):
    result = {"Authorization": f"Bearer {settings.token}"}
    if encrypted:
        result["X-VD-Accept-Enc"] = ALGORITHM
    return result


def encode(key, plaintext, aad=b""):
    nonce = os.urandom(12)
    return nonce + AESGCM(key).encrypt(nonce, plaintext, aad)


def decode(settings, response):
    assert response.headers["x-vd-body-enc"] == ALGORITHM
    assert response.headers["content-type"] == "application/octet-stream"
    data = response.content
    return AESGCM(settings.key).decrypt(data[:12], data[12:], b"")


def decoded_json(settings, response):
    return json.loads(decode(settings, response))


def upload(client, settings, audio, *, client_id="客户端-🗝", start=START, end=END, note=None, encrypted=True):
    data = {"started_at": start, "ended_at": end, "duration_ms": "120000"}
    if client_id is not None:
        data["client_id"] = client_id
    headers = header(settings, encrypted)
    if encrypted:
        headers["X-VD-Audio-Enc"] = ALGORITHM
        aad = (client_id or "").encode()
        audio = encode(settings.key, audio, aad)
        if note is not None:
            data["note_enc"] = base64.b64encode(
                encode(settings.key, note.encode(), b"vd-upload-note\x00" + aad)
            ).decode("ascii")
    elif note is not None:
        data["note"] = note
    return client.post(URL, headers=headers, data=data, files={"audio": ("clip.wav", audio, "audio/wav")})


def await_item(client, settings, recording_id, predicate):
    deadline = time.monotonic() + 7
    while time.monotonic() < deadline:
        item = decoded_json(settings, client.get(f"{URL}/{recording_id}", headers=header(settings)))
        if predicate(item):
            return item
        time.sleep(0.025)
    raise AssertionError(f"Timed out waiting for {recording_id}, last status: {item['status']}")


def test_auth_health_and_negotiation(settings):
    with TestClient(create_app(settings)) as client:
        health = client.get("/api/v1/health", headers={"X-VD-Accept-Enc": ALGORITHM})
        assert health.status_code == 200
        assert health.json()["captioner_configured"] is False
        paths = [
            ("POST", URL), ("GET", URL), ("GET", URL + "/missing"), ("GET", URL + "/missing/audio"),
            ("POST", URL + "/missing/retry"), ("DELETE", URL + "/missing"),
        ]
        for method, path in paths:
            for token in ({}, {"Authorization": "Bearer incorrect", "X-VD-Accept-Enc": ALGORITHM}):
                response = client.request(method, path, headers=token)
                assert response.status_code == 401
                assert response.json() == {"detail": "Unauthorized"}
        assert client.get(URL, headers=header(settings, False)).status_code == 406
        strict = client.post(URL, headers=header(settings))
        assert strict.status_code == 415
        assert "detail" in decoded_json(settings, strict)
        missing = client.get(URL + "/missing", headers=header(settings))
        assert missing.status_code == 404
        assert decoded_json(settings, missing) == {"detail": "Recording not found"}


def test_encrypted_upload_responses_storage_and_delete(settings, wav_audio):
    with TestClient(create_app(settings)) as client:
        response = upload(client, settings, wav_audio, note="私人备注")
        assert response.status_code == 201
        item = decoded_json(settings, response)
        assert item["client_id"] == "客户端-🗝"
        assert item["status"] == "pending_key"
        assert item["file_size_bytes"] == len(wav_audio)
        assert "note" not in item
        recording = f"{URL}/{item['id']}"

        listed = client.get(URL, headers=header(settings))
        assert decoded_json(settings, listed) == {"items": [item], "total": 1}
        detail = client.get(recording, headers=header(settings))
        assert decoded_json(settings, detail) == item
        assert detail.content != client.get(recording, headers=header(settings)).content

        encrypted = client.get(recording + "/audio", headers=header(settings))
        assert encrypted.status_code == 200
        assert encrypted.headers["x-vd-audio-type"] == "audio/wav"
        assert encrypted.headers["accept-ranges"] == "bytes"
        assert encrypted.headers["x-vd-total-size"] == str(len(wav_audio))
        assert decode(settings, encrypted) == wav_audio

        encrypted_chunk = client.get(recording + "/audio", headers={**header(settings), "Range": "bytes=0-5"})
        assert encrypted_chunk.status_code == 206
        assert encrypted_chunk.headers["x-vd-total-size"] == str(len(wav_audio))
        assert encrypted_chunk.headers["x-vd-range-start"] == "0"
        assert encrypted_chunk.headers["x-vd-range-end"] == "5"
        assert decode(settings, encrypted_chunk) == wav_audio[:6]

        blob = settings.data_dir / "audio" / "2026-12-07" / f"{item['id']}.enc"
        stored = blob.read_bytes()
        assert len(stored) == len(wav_audio) + 28
        assert wav_audio not in stored
        assert stored != encrypted.content
        assert stat.S_IMODE(blob.stat().st_mode) == 0o600
        for directory in (blob.parent, blob.parent.parent, settings.data_dir):
            assert stat.S_IMODE(directory.stat().st_mode) == 0o700
        db_path = settings.data_dir / "voice_diary.sqlite3"
        assert stat.S_IMODE(db_path.stat().st_mode) == 0o600
        with sqlite3.connect(db_path) as db:
            assert db.execute("PRAGMA journal_mode").fetchone() == ("wal",)
            private = db.execute("SELECT private_data FROM recordings").fetchone()[0]
            assert "私人备注".encode() not in private
            for suffix in ("-wal", "-shm"):
                companion = db_path.with_name(db_path.name + suffix)
                assert stat.S_IMODE(companion.stat().st_mode) == 0o600

        deleted = client.delete(recording, headers=header(settings))
        assert decoded_json(settings, deleted) == {"deleted": True, "id": item["id"]}
        assert not blob.exists()
        assert client.get(recording, headers=header(settings)).status_code == 404


def test_plain_upload_range_and_listing(settings, wav_audio):
    settings = replace(settings, require_encryption=False)
    with TestClient(create_app(settings)) as client:
        assert client.get(URL, headers=header(settings, False)).json() == {"items": [], "total": 0}
        first = upload(
            client, settings, wav_audio, client_id="first", encrypted=False,
            start="2026-12-06T18:59:00-05:00", end="2026-12-06T19:01:00-05:00",
        )
        second = upload(client, settings, wav_audio, client_id="second", encrypted=False)
        assert first.status_code == second.status_code == 201
        item = second.json()
        url = f"{URL}/{item['id']}/audio"
        headers = header(settings, False)
        full = client.get(url, headers=headers)
        assert full.status_code == 200
        assert full.headers["accept-ranges"] == "bytes"
        assert full.headers["content-type"] == "audio/wav"
        assert full.content == wav_audio
        for requested, start, end in (
            ("bytes=2-5", 2, 5), ("bytes=10-", 10, len(wav_audio) - 1),
            ("bytes=-4", len(wav_audio) - 4, len(wav_audio) - 1),
            ("bytes=1-9999999", 1, len(wav_audio) - 1),
        ):
            part = client.get(url, headers={**headers, "Range": requested})
            assert part.status_code == 206
            assert part.headers["content-range"] == f"bytes {start}-{end}/{len(wav_audio)}"
            assert part.content == wav_audio[start:end + 1]
        invalid = client.get(url, headers={**headers, "Range": f"bytes={len(wav_audio)}-"})
        assert invalid.status_code == 416
        assert invalid.headers["content-range"] == f"bytes */{len(wav_audio)}"
        page = client.get(URL, params={"date": "2026-12-07", "status": "pending_key", "limit": 1}, headers=headers)
        assert page.json() == {"items": [item], "total": 2}
        assert client.get(URL, params={"offset": 1}, headers=headers).json()["items"] == [first.json()]
        assert client.get(URL, params={"date": "20261207"}, headers=headers).status_code == 422
        assert client.get(URL, params={"limit": 201}, headers=headers).status_code == 422


def test_concurrent_idempotency_and_missing_client_id(settings, wav_audio):
    with TestClient(create_app(settings)) as client:
        with ThreadPoolExecutor(max_workers=4) as pool:
            responses = list(pool.map(lambda _: upload(client, settings, wav_audio), range(4)))
        assert sorted(response.status_code for response in responses) == [200, 200, 200, 201]
        items = [decoded_json(settings, response) for response in responses]
        assert len({item["id"] for item in items}) == 1
        assert len(list(settings.data_dir.glob("audio/*/*.enc"))) == 1
        for _ in range(2):
            response = upload(client, settings, wav_audio, client_id=None)
            assert response.status_code == 201
            assert decoded_json(settings, response)["client_id"] is None
        assert len(list(settings.data_dir.glob("audio/*/*.enc"))) == 3


def test_reject_bad_aad_tamper_bad_note_and_oversize(settings, wav_audio):
    data = {"started_at": START, "ended_at": END, "duration_ms": "1", "client_id": "right"}
    headers = {**header(settings), "X-VD-Audio-Enc": ALGORITHM}
    sealed = encode(settings.key, wav_audio, b"right")
    bad_audio = (
        encode(settings.key, wav_audio, b"wrong"),
        sealed[:-1] + bytes([sealed[-1] ^ 1]),
        b"short",
    )
    with TestClient(create_app(settings)) as client:
        for audio in bad_audio:
            response = client.post(URL, headers=headers, data=data, files={"audio": ("a.wav", audio)})
            assert response.status_code == 400
            assert decoded_json(settings, response) == {"detail": "Invalid encrypted upload"}
        with_bad_note = client.post(
            URL, headers=headers, data={**data, "note_enc": "!"}, files={"audio": ("a.wav", sealed)},
        )
        assert with_bad_note.status_code == 400
        with_plain_note = client.post(
            URL, headers=headers, data={**data, "note": "do not accept"}, files={"audio": ("a.wav", sealed)},
        )
        assert with_plain_note.status_code == 422
        oversize = client.post(
            URL, headers=headers, data=data, files={"audio": ("a.wav", b"a" * (MAX_AUDIO + 29))},
        )
        assert oversize.status_code == 413
        assert not list(settings.data_dir.glob("audio/*/*.enc"))


def test_pending_key_retry_to_caption_and_diary(settings, wav_audio):
    calls = []

    def handle(request):
        calls.append(request)
        assert request.url.path.endswith("/compatible-mode/v1/chat/completions")
        assert request.headers["authorization"] == "Bearer newly-added-test-key"
        payload = json.loads(request.content)
        assert payload["model"] == "qwen-audio-3.1-captioner"
        parts = payload["messages"][0]["content"]
        assert "segments" in parts[1]["text"]
        sent = parts[0]["input_audio"]
        assert sent["format"] == "mp3"
        assert base64.b64decode(sent["data"].split(",")[1]).startswith(b"ID3")
        if len(calls) == 1:
            answer = "```json\n" + json.dumps({
                "transcript": "我看见了晚霞。", "summary": "看晚霞", "mood": "放松", "scene": "户外",
                "speakers": ["说话人1"],
                "segments": [{"start_sec": 0, "end_sec": 0.02, "speaker": "说话人1", "text": "我看见了晚霞。"}],
            }) + "\n```"
        else:
            answer = "一段普通的字幕。"
        return httpx.Response(200, json={
            "choices": [{"message": {"content": answer}}],
            "usage": {"prompt_tokens": 23, "completion_tokens": 9},
        })

    upstream = Captioner(settings.dashscope_url, transport=httpx.MockTransport(handle))
    with TestClient(create_app(settings, upstream)) as client:
        created = decoded_json(settings, upload(client, settings, wav_audio, note="仅存于日记"))
        recording = f"{URL}/{created['id']}"
        assert created["status"] == "pending_key"
        waiting = client.post(recording + "/retry", headers=header(settings))
        assert decoded_json(settings, waiting)["status"] == "pending_key"
        assert not calls

        settings.hermes_env.write_text("DASHSCOPE_API_KEY=newly-added-test-key\n")
        assert client.get("/api/v1/health").json()["captioner_configured"]
        retry = client.post(recording + "/retry", headers=header(settings))
        assert decoded_json(settings, retry)["status"] == "queued"
        finished = await_item(client, settings, created["id"], lambda item: item["diary_synced"])
        assert finished["status"] == "completed"
        assert finished["transcript"] == "我看见了晚霞。"
        assert finished["segments"][0]["end_sec"] == 0.02
        assert finished["usage"] == {"prompt_tokens": 23, "completion_tokens": 9}
        assert len(finished["diary_paths"]) == 2
        db = settings.data_dir / "voice_diary.sqlite3"
        with sqlite3.connect(db) as connection:
            private = connection.execute("SELECT private_data FROM recordings").fetchone()[0]
            assert "晚霞".encode() not in private

        other = decoded_json(settings, upload(client, settings, wav_audio, client_id="fallback"))
        fallback = await_item(client, settings, other["id"], lambda item: item["diary_synced"])
        assert fallback["transcript"] == "一段普通的字幕。"
        assert fallback["segments"] == []
        client.post(recording + "/retry", headers=header(settings))
        assert len(calls) == 2


def test_android_m4a_encrypted_filename(settings):
    audio = b"Android MediaRecorder m4a fixture"
    aad = b"5b9b3d21-36b4-4abc-b8a4-123456789012"
    headers = {
        **header(settings), "X-VD-Audio-Enc": ALGORITHM, "X-VD-Audio-Mime": "audio/mp4",
    }
    with TestClient(create_app(settings)) as client:
        uploaded = client.post(
            URL, headers=headers,
            data={"client_id": aad.decode(), "started_at": START, "ended_at": END, "duration_ms": "1"},
            files={"audio": ("clip.m4a.enc", encode(settings.key, audio, aad), "application/octet-stream")},
        )
        assert uploaded.status_code == 201
        item = decoded_json(settings, uploaded)
        assert item["mime_type"] == "audio/mp4"
        downloaded = client.get(f"{URL}/{item['id']}/audio", headers=header(settings))
        assert downloaded.headers["x-vd-audio-type"] == "audio/mp4"
        assert decode(settings, downloaded) == audio


def test_encrypted_debug_log_upload_and_redaction(settings):
    from base64 import b64encode

    with TestClient(create_app(settings)) as client:
        raw_payload = json.dumps({
            "logs": "[16:50:00] [ERROR] [SYNC] failed Authorization: Bearer supersecret12345\nline2",
            "entry_count": 2,
            "app_version": "1.3.20",
            "device_model": "OnePlus Test",
            "android_version": "15",
            "note": "upload check",
        }).encode("utf-8")
        sealed_b64 = b64encode(encode(settings.key, raw_payload)).decode("ascii")
        resp = client.post(
            "/api/v1/debug/logs",
            headers={**header(settings), "X-VD-Body-Enc": "aes-256-gcm-b64"},
            json={"enc": sealed_b64},
        )
        assert resp.status_code == 201
        body = decoded_json(settings, resp)
        assert body["saved"] is True
        assert body["entries"] == 2
        saved_file = settings.data_dir / "client_logs" / body["filename"]
        assert saved_file.is_file()
        content = saved_file.read_text(encoding="utf-8")
        assert "supersecret12345" not in content
        assert "[REDACTED]" in content
        assert "app_version: 1.3.20" in content
