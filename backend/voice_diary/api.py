import json
import logging
import re
import secrets
import sqlite3
import threading
import time
from asyncio import Semaphore
from base64 import b64decode, b64encode
from collections import OrderedDict
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from datetime import date as calendar_date
from hmac import compare_digest
from pathlib import PurePath

from cryptography.exceptions import InvalidTag
from fastapi import APIRouter, Depends, FastAPI, HTTPException, Query, Request
from fastapi.exceptions import RequestValidationError
from python_multipart.multipart import parse_options_header
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile
from starlette.formparsers import MultiPartException, MultiPartParser
from starlette.responses import JSONResponse, Response, StreamingResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from .captioner import AUDIO_FORMATS, Captioner
from .config import SHANGHAI, Settings
from .refresh import RefreshBroker
from .crypto import ALGORITHM, NOTE_AAD, OVERHEAD, Encryption, json_bytes
from .files import atomic_write, private_dir
from .storage import STATUSES, Store, now
from .worker import Worker

MAX_AUDIO = 64 * 1024 * 1024
MAX_REQUEST = MAX_AUDIO + 128 * 1024
MAX_NOTE = 8192
UPLOAD_FIELDS = {"audio", "client_id", "started_at", "ended_at", "duration_ms", "note", "note_enc"}
NO_STORE = {"Cache-Control": "no-store", "Vary": "X-VD-Accept-Enc", "X-Content-Type-Options": "nosniff"}
RANGE = re.compile(r"bytes=([0-9]*)-([0-9]*)", re.IGNORECASE)
log = logging.getLogger(__name__)


class RequestTooLarge(MultiPartException):
    pass


class MemoryMultipart(MultiPartParser):
    # The request limit is enforced before writing chunks into UploadFile.
    spool_max_size = MAX_REQUEST
    complete = False

    def on_part_end(self) -> None:
        if self._current_part.file is None:
            try:
                self._current_part.data.decode("utf-8")
            except UnicodeDecodeError:
                raise MultiPartException("Invalid UTF-8 field") from None
        super().on_part_end()

    def on_end(self) -> None:
        self.complete = True

    async def parse(self):
        form = await super().parse()
        if not self.complete:
            await form.close()
            raise MultiPartException("Incomplete multipart upload")
        return form


async def limited_body(request: Request):
    length = request.headers.get("content-length")
    if length is not None:
        try:
            if int(length) > MAX_REQUEST:
                raise RequestTooLarge("Upload too large")
        except ValueError:
            raise MultiPartException("Invalid Content-Length") from None
    size = 0
    async for chunk in request.stream():
        size += len(chunk)
        if size > MAX_REQUEST:
            raise RequestTooLarge("Upload too large")
        yield chunk


def required_text(form: dict, name: str) -> str:
    value = form.get(name)
    if not isinstance(value, str) or not value:
        raise HTTPException(422, f"{name} is required")
    return value


def parse_upload(form: dict, audio: bytes, encrypted: bool, encryption: Encryption) -> tuple:
    upload = form.get("audio")
    if not isinstance(upload, UploadFile):
        raise HTTPException(422, "audio is required")
    filename = (upload.filename or "").lower()
    if encrypted:
        filename = filename.removesuffix(".enc")
    suffix = PurePath(filename).suffix
    if suffix not in AUDIO_FORMATS:
        raise HTTPException(415, "Unsupported audio extension")
    mime_type = AUDIO_FORMATS[suffix][0]

    client_id = form.get("client_id") or None
    if client_id is not None and (not isinstance(client_id, str) or len(client_id.encode()) > 255):
        raise HTTPException(422, "Invalid client_id")
    aad = client_id.encode() if client_id is not None else b""
    if encrypted:
        if "note" in form:
            raise HTTPException(422, "Use note_enc for encrypted uploads")
        try:
            audio = encryption.open(encryption.wire, audio, aad)
            note_encoded = form.get("note_enc")
            note = None
            if note_encoded is not None:
                if not isinstance(note_encoded, str):
                    raise ValueError
                note_blob = b64decode(note_encoded, validate=True)
                if b64encode(note_blob).decode("ascii") != note_encoded:
                    raise ValueError
                note = encryption.open(encryption.wire, note_blob, NOTE_AAD + aad).decode("utf-8")
        except (InvalidTag, ValueError):
            raise HTTPException(400, "Invalid encrypted upload") from None
    else:
        if "note_enc" in form:
            raise HTTPException(422, "note_enc requires an encrypted upload")
        note = form.get("note")
    if not audio:
        raise HTTPException(422, "audio is empty")
    if len(audio) > MAX_AUDIO:
        raise HTTPException(413, "Audio exceeds 64 MiB")
    if note is not None and (not isinstance(note, str) or len(note.encode()) > MAX_NOTE):
        raise HTTPException(422, "Note exceeds 8,192 UTF-8 bytes")

    try:
        started = datetime.fromisoformat(required_text(form, "started_at"))
        ended = datetime.fromisoformat(required_text(form, "ended_at"))
        if started.utcoffset() is None or ended.utcoffset() is None or ended < started:
            raise ValueError
        started_utc = started.astimezone(UTC).isoformat(timespec="microseconds")
        local_date = started.astimezone(SHANGHAI).date().isoformat()
    except (ValueError, OverflowError):
        raise HTTPException(422, "Use ordered ISO-8601 timestamps with UTC offsets") from None
    duration = required_text(form, "duration_ms")
    if len(duration) > 19 or not duration.isascii() or not duration.isdecimal() or int(duration) >= 2**63:
        raise HTTPException(422, "Invalid duration_ms")
    return audio, {
        "client_id": client_id, "started_at": started.isoformat(), "ended_at": ended.isoformat(),
        "started_utc": started_utc, "local_date": local_date, "duration_ms": int(duration),
        "mime_type": mime_type,
    }, note


def audio_range(value: str | None, length: int) -> tuple[int, int] | None:
    if not value or not value.lower().startswith("bytes=") or "," in value:
        return None
    match = RANGE.fullmatch(value)
    if match:
        first, last = match.groups()
        try:
            if not first and last and int(last) > 0:
                return max(0, length - int(last)), length - 1
            if first:
                start = int(first)
                end = min(int(last), length - 1) if last else length - 1
                if start <= end:
                    return start, end
        except ValueError:
            pass
    raise HTTPException(416, "Range not satisfiable", headers={
        "Content-Range": f"bytes */{length}", "Accept-Ranges": "bytes",
    })


def chunks(data: bytes, start: int, end: int):
    view = memoryview(data)
    for offset in range(start, end + 1, 64 * 1024):
        yield view[offset:min(offset + 64 * 1024, end + 1)]


def create_app(settings: Settings, captioner: Captioner | None = None) -> FastAPI:
    encryption = Encryption(settings.key)
    store = Store(settings.data_dir, encryption, audio_dir=settings.audio_dir)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        with store.serve():
            worker = Worker(settings, store, captioner or Captioner(settings.dashscope_url))
            app.state.worker = worker
            app.state.upload_slots = Semaphore(4)
            worker.thread.start()
            try:
                yield
            finally:
                worker.stop.set()
                worker.wake.set()
                await run_in_threadpool(worker.thread.join)

    app = FastAPI(
        title="Halna Voice Diary", version="1.0.0", lifespan=lifespan,
        docs_url=None, redoc_url=None, openapi_url=None,
    )

    def authorize(request: Request) -> None:
        scheme, _, token = request.headers.get("authorization", "").partition(" ")
        if scheme.lower() != "bearer" or not compare_digest(token.encode(), settings.token.encode()):
            raise HTTPException(401, "Unauthorized", headers={"WWW-Authenticate": "Bearer"})
        accept = request.headers.get("x-vd-accept-enc", "")
        if accept == ALGORITHM:
            request.state.encrypted = True
        elif accept or settings.require_encryption:
            raise HTTPException(406, "Send X-VD-Accept-Enc: aes-256-gcm")

    def encrypted_body(body: bytes, status: int, headers: dict) -> Response:
        return Response(
            encryption.seal(encryption.wire, body), status_code=status,
            headers={**headers, "X-VD-Body-Enc": ALGORITHM},
            media_type="application/octet-stream",
        )

    def reply(
        request: Request, value: object, status: int = 200, headers: dict | None = None
    ) -> Response:
        response_headers = {**NO_STORE, **(headers or {})}
        if getattr(request.state, "encrypted", False):
            return encrypted_body(json_bytes(value), status, response_headers)
        return JSONResponse(value, status_code=status, headers=response_headers)

    @app.exception_handler(StarletteHTTPException)
    async def http_error(request: Request, error: StarletteHTTPException):
        return reply(request, {"detail": error.detail}, error.status_code, error.headers)

    @app.exception_handler(RequestValidationError)
    async def validation_error(request: Request, error: RequestValidationError):
        return reply(request, {"detail": "Invalid request parameters"}, 422)

    @app.exception_handler(OSError)
    @app.exception_handler(sqlite3.Error)
    @app.exception_handler(InvalidTag)
    async def storage_error(request: Request, error: Exception):
        log.error("Request storage failure (%s)", type(error).__name__)
        return reply(request, {"detail": "Could not access recording data"}, 500)

    @app.get("/api/v1/health")
    def health(request: Request):
        return reply(request, {
            "status": "ok", "version": "1.0.0", "captioner_configured": bool(settings.captioner_key()),
            "model": settings.model, "obsidian_vault_exists": settings.vault.is_dir(), "server_time": now(),
        })

    recordings = APIRouter(prefix="/api/v1/recordings", dependencies=[Depends(authorize)])

    def save(form: dict, audio: bytes, encrypted: bool):
        audio, metadata, note = parse_upload(form, audio, encrypted, encryption)
        metadata.update(status="queued" if settings.captioner_key() else "pending_key", model=settings.model)
        row, created = store.add(audio, metadata, note)
        return store.item(row), created

    @recordings.post("")
    async def upload(request: Request):
        mode = request.headers.get("x-vd-audio-enc", "")
        encrypted = mode == ALGORITHM
        if not encrypted and (mode or settings.require_encryption):
            raise HTTPException(415, "Send X-VD-Audio-Enc: aes-256-gcm")
        content_type, options = parse_options_header(request.headers.get("content-type", ""))
        if content_type != b"multipart/form-data":
            raise HTTPException(415, "Expected multipart/form-data")
        if options.get(b"charset", b"utf-8").lower() != b"utf-8":
            raise HTTPException(415, "Multipart fields must use UTF-8")
        async with request.app.state.upload_slots:
            try:
                parts = await MemoryMultipart(
                    request.headers, limited_body(request), max_files=1, max_fields=6, max_part_size=16 * 1024,
                ).parse()
            except RequestTooLarge:
                raise HTTPException(413, "Upload too large") from None
            except MultiPartException:
                raise HTTPException(400, "Invalid multipart upload") from None
            try:
                form = dict(parts)
                if len(form) != len(parts.multi_items()) or form.keys() - UPLOAD_FIELDS:
                    raise HTTPException(422, "Unexpected or duplicate upload field")
                file = form.get("audio")
                if not isinstance(file, UploadFile):
                    raise HTTPException(422, "audio is required")
                audio = await file.read(MAX_AUDIO + (OVERHEAD if encrypted else 0) + 1)
                if len(audio) > MAX_AUDIO + (OVERHEAD if encrypted else 0):
                    raise HTTPException(413, "Audio exceeds 64 MiB")
                result, created = await run_in_threadpool(save, form, audio, encrypted)
            finally:
                await parts.close()
        if created:
            request.app.state.worker.wake.set()
        return reply(request, result, 201 if created else 200)

    @recordings.get("")
    def list_recordings(
        request: Request, limit: int = Query(50, ge=1, le=200),
        offset: int = Query(0, ge=0, le=2**63 - 1), date: str | None = None,
        status: str | None = None,
    ):
        if date is not None:
            try:
                if date != calendar_date.fromisoformat(date).isoformat():
                    raise ValueError
            except ValueError:
                raise HTTPException(422, "date must use YYYY-MM-DD") from None
        if status is not None and status not in STATUSES:
            raise HTTPException(422, "Invalid recording status")
        return reply(request, store.list(limit, offset, date, status))

    def find(recording_id: str):
        row = store.find(recording_id)
        if row is None:
            raise HTTPException(404, "Recording not found")
        return row

    async def read_encrypted_json_body(
        request: Request,
        max_bytes: int = 256 * 1024,
        *,
        allow_empty: bool = False,
        label: str = "payload",
    ) -> dict | None:
        raw = await request.body()
        if not raw and allow_empty:
            return None
        if len(raw) > max_bytes:
            raise HTTPException(413, f"{label.capitalize()} too large")
        body_enc = request.headers.get("x-vd-body-enc", "").strip().lower()
        if body_enc == ALGORITHM:
            try:
                raw = encryption.open(encryption.wire, raw)
            except (InvalidTag, ValueError):
                raise HTTPException(400, f"Invalid encrypted {label}") from None
        elif body_enc == f"{ALGORITHM}-b64":
            # WAF-friendly ASCII JSON envelope: {"enc": "<standard-base64-ciphertext>"}
            try:
                envelope = json.loads(raw.decode("utf-8"))
                if not isinstance(envelope, dict) or not isinstance(envelope.get("enc"), str):
                    raise ValueError
                cipher = b64decode(envelope["enc"], validate=True)
                raw = encryption.open(encryption.wire, cipher)
            except (InvalidTag, ValueError, UnicodeDecodeError):
                raise HTTPException(400, f"Invalid encrypted {label}") from None
        elif body_enc or settings.require_encryption:
            raise HTTPException(415, "Send X-VD-Body-Enc: aes-256-gcm or aes-256-gcm-b64")
        try:
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError
        except (ValueError, UnicodeDecodeError):
            raise HTTPException(422, f"Invalid JSON {label}") from None
        return payload

    @recordings.post("/text")
    async def upload_text_dictation(request: Request):
        payload = await read_encrypted_json_body(request, max_bytes=384 * 1024, label="text payload")
        assert payload is not None

        text = str(payload.get("text") or "").strip()
        if not text or len(text) > 16000:
            raise HTTPException(422, "text must be 1..16000 characters")
        client_id = str(payload.get("client_id") or "").strip() or None
        if client_id is not None and not re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", client_id):
            raise HTTPException(422, "Invalid client_id")

        now_dt = datetime.now(SHANGHAI)
        started_raw = str(payload.get("started_at") or now_dt.isoformat(timespec="seconds")).strip()
        ended_raw = str(payload.get("ended_at") or started_raw).strip()
        try:
            started_dt = datetime.fromisoformat(started_raw)
            ended_dt = datetime.fromisoformat(ended_raw)
        except ValueError:
            raise HTTPException(422, "started_at/ended_at must be ISO-8601") from None
        if started_dt.tzinfo is None:
            started_dt = started_dt.replace(tzinfo=SHANGHAI)
        if ended_dt.tzinfo is None:
            ended_dt = ended_dt.replace(tzinfo=SHANGHAI)
        if ended_dt < started_dt:
            ended_dt = started_dt
        duration_ms = max(1000, int((ended_dt - started_dt).total_seconds() * 1000))
        source_app = str(payload.get("source_app") or "").strip()[:48]
        metadata = {
            "client_id": client_id,
            "started_at": started_dt.isoformat(),
            "ended_at": ended_dt.isoformat(),
            "started_utc": started_dt.astimezone(UTC).isoformat().replace("+00:00", "Z"),
            "local_date": started_dt.astimezone(SHANGHAI).date().isoformat(),
            "duration_ms": duration_ms,
            "model": "voice-input-ime",
        }
        # Save voice-input text directly with ZERO LLM calls and merge consecutive
        # text entries between audio recordings into one single window.
        row, created, changed = await run_in_threadpool(
            store.add_or_merge_text_recording, metadata, text, source_app
        )
        if changed:
            request.app.state.worker.wake.set()
        return reply(request, store.item(row), status=201 if created else 200)

    @recordings.get("/{recording_id}")
    def get_recording(request: Request, recording_id: str):
        return reply(request, store.item(find(recording_id)))

    audio_stream_cache: OrderedDict[str, tuple[float, bytes, str]] = OrderedDict()
    audio_cache_lock = threading.Lock()
    AUDIO_CACHE_MAX = 2
    AUDIO_CACHE_TTL_SEC = 90.0

    def read_audio_cached(row) -> tuple[bytes, str]:
        rec_id = row["id"]
        now_m = time.monotonic()
        with audio_cache_lock:
            cached = audio_stream_cache.get(rec_id)
            if cached is not None:
                ts, blob, mime = cached
                if now_m - ts <= AUDIO_CACHE_TTL_SEC:
                    audio_stream_cache.move_to_end(rec_id)
                    return blob, mime
                audio_stream_cache.pop(rec_id, None)
        blob = store.read_audio(row)
        mime = row["mime_type"]
        with audio_cache_lock:
            audio_stream_cache[rec_id] = (now_m, blob, mime)
            audio_stream_cache.move_to_end(rec_id)
            while len(audio_stream_cache) > AUDIO_CACHE_MAX:
                audio_stream_cache.popitem(last=False)
        return blob, mime

    @recordings.get("/{recording_id}/audio")
    def get_audio(request: Request, recording_id: str):
        row = find(recording_id)
        try:
            audio, mime = read_audio_cached(row)
        except FileNotFoundError:
            raise HTTPException(404, "Audio not found") from None
        length = len(audio)
        range_header = request.headers.get("range")
        if getattr(request.state, "encrypted", False):
            if range_header:
                selected = audio_range(range_header, length)
                if selected is not None:
                    start, end = selected
                    return encrypted_body(audio[start : end + 1], 206, {
                        **NO_STORE,
                        "X-VD-Audio-Type": mime,
                        "X-VD-Total-Size": str(length),
                        "X-VD-Range-Start": str(start),
                        "X-VD-Range-End": str(end),
                        "Accept-Ranges": "bytes",
                    })
            return encrypted_body(audio, 200, {
                **NO_STORE,
                "X-VD-Audio-Type": mime,
                "X-VD-Total-Size": str(length),
                "Accept-Ranges": "bytes",
            })
        selected = audio_range(range_header, length)
        headers = {**NO_STORE, "Accept-Ranges": "bytes"}
        if selected is None:
            start, end, status = 0, length - 1, 200
        else:
            start, end = selected
            status = 206
            headers["Content-Range"] = f"bytes {start}-{end}/{length}"
        headers["Content-Length"] = str(end - start + 1)
        return StreamingResponse(chunks(audio, start, end), status, headers, mime)

    @recordings.post("/{recording_id}/retry")
    def retry(request: Request, recording_id: str):
        row = store.retry(recording_id, bool(settings.captioner_key()), settings.model)
        if row is None:
            raise HTTPException(404, "Recording not found")
        request.app.state.worker.wake.set()
        return reply(request, store.item(row))

    @recordings.delete("/{recording_id}")
    def delete(request: Request, recording_id: str):
        if not store.delete(recording_id):
            raise HTTPException(404, "Recording not found")
        return reply(request, {"deleted": True, "id": recording_id})

    coach = APIRouter(prefix="/api/v1/coach", dependencies=[Depends(authorize)])

    @coach.get("/overview")
    def coach_overview(request: Request):
        return reply(request, store.coach_overview())

    @coach.post("/usage")
    async def upload_usage(request: Request):
        payload = await read_encrypted_json_body(request, max_bytes=384 * 1024, label="usage payload")
        assert payload is not None
        saved = await run_in_threadpool(store.save_usage_snapshot, payload)
        try:
            await run_in_threadpool(request.app.state.worker.diary.sync_tasks_board, store.coach_overview())
        except Exception:
            pass
        return reply(request, saved)

    @coach.post("/tasks/{task_id}/toggle")
    def toggle_task(request: Request, task_id: str):
        updated = store.toggle_task(task_id)
        if updated is None:
            raise HTTPException(404, "Task not found")
        try:
            request.app.state.worker.diary.sync_tasks_board(store.coach_overview())
        except Exception:
            pass
        return reply(request, updated)

    @coach.delete("/tasks/{task_id}")
    def delete_task(request: Request, task_id: str):
        if not store.delete_task(task_id):
            raise HTTPException(404, "Task not found")
        try:
            request.app.state.worker.diary.sync_tasks_board(store.coach_overview())
        except Exception:
            pass
        return reply(request, {"deleted": True, "id": task_id})

    @coach.get("/clarifications")
    def list_clarifications(request: Request, date: str | None = None, limit: int = Query(50, ge=1, le=200)):
        if date is not None:
            try:
                if date != calendar_date.fromisoformat(date).isoformat():
                    raise ValueError
            except ValueError:
                raise HTTPException(422, "date must use YYYY-MM-DD") from None
        return reply(request, {"items": store.list_open_clarifications(local_date=date, limit=limit)})

    @coach.post("/clarifications/{clarification_id}/resolve")
    async def resolve_clarification(request: Request, clarification_id: str):
        payload = await read_encrypted_json_body(
            request, max_bytes=24 * 1024, allow_empty=True, label="answer payload"
        )
        answer = payload.get("answer") if isinstance(payload, dict) and isinstance(payload.get("answer"), str) else None
        updated = store.resolve_clarification(clarification_id, answer=answer)
        if updated is None:
            raise HTTPException(404, "Clarification not found")
        try:
            request.app.state.worker.diary.sync_clarifications_board(store.list_open_clarifications(limit=50))
            request.app.state.worker.diary.sync_tasks_board(store.coach_overview())
        except Exception:
            pass
        return reply(request, updated)

    summaries = APIRouter(prefix="/api/v1/summaries", dependencies=[Depends(authorize)])

    def validate_iso_date(local_date: str) -> str:
        try:
            if local_date != calendar_date.fromisoformat(local_date).isoformat():
                raise ValueError
        except ValueError:
            raise HTTPException(422, "date must use YYYY-MM-DD") from None
        return local_date

    @summaries.get("/{local_date}")
    def get_summary(request: Request, local_date: str):
        validate_iso_date(local_date)
        doc = store.get_daily_summary(local_date)
        if doc is None:
            raise HTTPException(404, "Summary not found")
        return reply(request, doc)

    @summaries.post("/{local_date}/generate")
    async def generate_summary(request: Request, local_date: str, force: bool = False):
        validate_iso_date(local_date)
        doc = await run_in_threadpool(
            request.app.state.worker.generate_daily_summary, local_date, force=force,
        )
        if doc is None:
            raise HTTPException(404, "No activity recorded for this date")
        return reply(request, doc)

    life_router = APIRouter(prefix="/api/v1/life", dependencies=[Depends(authorize)])

    async def read_encrypted_json(request: Request, max_bytes: int = 384 * 1024) -> dict:
        payload = await read_encrypted_json_body(request, max_bytes=max_bytes, label="payload")
        assert payload is not None
        return payload

    broker = RefreshBroker()

    def snapshot_times():
        day = datetime.now(SHANGHAI).date().isoformat()
        health = store.get_health_snapshot(day) or {}
        sleep = health.get("sleep") or {}
        return {
            "usage_uploaded_at": (store.latest_usage_snapshot(day) or {}).get("updated_at"),
            "health_uploaded_at": health.get("updated_at"),
            "heart_rate_measured_at": (health.get("heart_rate") or {}).get("measured_at") or None,
            "sleep_started_at": sleep.get("bedtime") or None,
            "sleep_ended_at": sleep.get("wake_time") or None,
            "location_recorded_at": (store.latest_location_ping() or {}).get("recorded_at"),
        }

    @life_router.post("/refresh")
    async def request_refresh(request: Request):
        payload = await read_encrypted_json(request, max_bytes=1024)
        if payload != {"action": "refresh"}:
            raise HTTPException(422, "Only refresh is supported")
        status = await broker.request()
        return reply(request, {"status": status, **await run_in_threadpool(snapshot_times)})

    @life_router.get("/refresh/wait")
    async def wait_refresh(request: Request):
        ticket = await broker.listen(request)
        return reply(request, {"ticket": ticket or ""})

    @life_router.post("/refresh/finish")
    async def finish_refresh(request: Request):
        payload = await read_encrypted_json(request, max_bytes=1024)
        return reply(request, {"accepted": broker.finish(payload.get("ticket"), payload.get("status"))})

    @life_router.get("/overview")
    async def life_overview(request: Request, date: str | None = None):
        if date is not None:
            validate_iso_date(date)
        doc = await run_in_threadpool(store.life_overview, date, include_weather=True)
        return reply(request, doc)

    @life_router.get("/health/history")
    async def health_history(request: Request, days: int = 30, include_samples: bool = False):
        bounded = max(1, min(90, int(days)))
        items = await run_in_threadpool(store.list_health_history, bounded, include_samples=include_samples)
        return reply(request, {"days": bounded, "items": items})

    @life_router.post("/telemetry")
    async def upload_life_telemetry(request: Request):
        payload = await read_encrypted_json(request)
        loc = payload.get("location")
        health = payload.get("health")
        if not isinstance(loc, dict) and not isinstance(health, dict):
            raise HTTPException(422, "Provide at least one of location or health")
        if isinstance(loc, dict):
            try:
                lat = float(loc["lat"])
                lon = float(loc["lon"])
                if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                    raise ValueError
            except (KeyError, TypeError, ValueError):
                raise HTTPException(422, "Invalid location lat/lon") from None
            await run_in_threadpool(store.add_location_ping, loc)
        if isinstance(health, dict):
            await run_in_threadpool(store.save_health_snapshot, health)
        doc = await run_in_threadpool(store.life_overview, None, include_weather=True)
        try:
            await run_in_threadpool(request.app.state.worker.diary.sync_tasks_board, store.coach_overview())
        except Exception:
            pass
        return reply(request, doc)

    @life_router.post("/places")
    async def save_place(request: Request):
        payload = await read_encrypted_json(request)
        try:
            lat = float(payload["lat"])
            lon = float(payload["lon"])
            if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                raise ValueError
        except (KeyError, TypeError, ValueError):
            raise HTTPException(422, "Invalid place lat/lon") from None
        await run_in_threadpool(store.upsert_saved_place, payload)
        doc = await run_in_threadpool(store.life_overview, None, include_weather=True)
        try:
            await run_in_threadpool(request.app.state.worker.diary.sync_tasks_board, store.coach_overview())
        except Exception:
            pass
        return reply(request, doc)

    @life_router.delete("/places/{place_id}")
    async def delete_place(request: Request, place_id: str):
        deleted = await run_in_threadpool(store.delete_saved_place, place_id)
        if not deleted:
            raise HTTPException(404, "Place not found")
        doc = await run_in_threadpool(store.life_overview, None, include_weather=True)
        try:
            await run_in_threadpool(request.app.state.worker.diary.sync_tasks_board, store.coach_overview())
        except Exception:
            pass
        return reply(request, doc)

    # ---- 4-digit host-generated one-time pairing ----
    pair_lock = threading.Lock()
    pair_state: dict = {"code": None, "expires_mono": 0.0, "expires_at": "", "failures": 0}
    PAIR_TTL_SEC = 300
    PAIR_MAX_FAILURES = 5

    @app.post("/api/v1/pair/start")
    def start_pairing(request: Request):
        scheme, _, token = request.headers.get("authorization", "").partition(" ")
        if scheme.lower() != "bearer" or not compare_digest(token.encode(), settings.token.encode()):
            raise HTTPException(401, "Unauthorized", headers={"WWW-Authenticate": "Bearer"})
        peer = request.client.host if request.client else ""
        if peer not in {"127.0.0.1", "::1", "localhost", "testclient"}:
            raise HTTPException(403, "Pairing codes can only be generated locally on the host")
        code = f"{secrets.randbelow(10000):04d}"
        exp_dt = datetime.now(SHANGHAI) + timedelta(seconds=PAIR_TTL_SEC)
        exp_iso = exp_dt.isoformat(timespec="seconds")
        with pair_lock:
            pair_state["code"] = code
            pair_state["expires_mono"] = time.monotonic() + PAIR_TTL_SEC
            pair_state["expires_at"] = exp_iso
            pair_state["failures"] = 0
        return JSONResponse(
            {"code": code, "ttl_seconds": PAIR_TTL_SEC, "expires_at": exp_iso, "max_attempts": PAIR_MAX_FAILURES},
            headers=NO_STORE,
        )

    @app.post("/api/v1/pair/claim")
    async def claim_pairing(request: Request):
        raw = await request.body()
        if len(raw) > 4096:
            raise HTTPException(413, "Payload too large")
        try:
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError
        except (ValueError, UnicodeDecodeError):
            raise HTTPException(422, "Invalid JSON payload") from None
        code = str(payload.get("code") or "").strip()
        if not re.fullmatch(r"\d{4}", code):
            raise HTTPException(422, "请输入 4 位数字配对码")

        with pair_lock:
            active_code = pair_state.get("code")
            if not active_code or time.monotonic() > float(pair_state.get("expires_mono") or 0.0):
                pair_state["code"] = None
                pair_state["failures"] = 0
                raise HTTPException(400, "配对码不存在或已过期，请在电脑端运行 vd-pair 生成新的配对码")
            if not compare_digest(code, active_code):
                pair_state["failures"] = int(pair_state.get("failures") or 0) + 1
                remaining = PAIR_MAX_FAILURES - pair_state["failures"]
                if remaining <= 0:
                    pair_state["code"] = None
                    pair_state["failures"] = 0
                    raise HTTPException(429, "输错次数过多，配对码已自动作废，请在电脑端重新运行 vd-pair")
                raise HTTPException(403, f"配对码错误，还剩 {remaining} 次机会")
            # Single-use: burn immediately on success
            pair_state["code"] = None
            pair_state["failures"] = 0

        return JSONResponse(
            {
                "token": settings.token,
                "encryption_key": b64encode(settings.key).decode("ascii"),
                "model": settings.model,
                "require_encryption": settings.require_encryption,
            },
            headers=NO_STORE,
        )

    debug_router = APIRouter(prefix="/api/v1/debug", dependencies=[Depends(authorize)])
    _log_redact_re = re.compile(
        r"(?i)(bearer\s+[A-Za-z0-9._-]+|(?:token|encryption_key|api_key|password)\s*[:=]\s*\"?[A-Za-z0-9+/=._-]{8,}\"?)"
    )

    @debug_router.post("/logs")
    async def upload_debug_logs(request: Request):
        payload = await read_encrypted_json_body(request, max_bytes=512 * 1024, label="debug log payload")
        assert payload is not None
        raw_logs = payload.get("logs")
        if not isinstance(raw_logs, str) or not raw_logs.strip():
            raise HTTPException(422, "logs must be a non-empty string")
        app_version = str(payload.get("app_version") or "unknown")[:40]
        device_model = str(payload.get("device_model") or "unknown")[:80]
        android_version = str(payload.get("android_version") or "unknown")[:40]
        entry_count = payload.get("entry_count")
        try:
            entry_count_int = max(0, int(entry_count)) if entry_count is not None else raw_logs.count("\n") + 1
        except (TypeError, ValueError):
            entry_count_int = raw_logs.count("\n") + 1
        note = str(payload.get("note") or "").strip()[:300]

        sanitized = _log_redact_re.sub("[REDACTED]", raw_logs).strip()
        ts_now = datetime.now(SHANGHAI)
        ts_slug = ts_now.strftime("%Y%m%d_%H%M%S")
        fname = f"phone_{ts_slug}_{secrets.token_hex(3)}.log"
        header = (
            f"# Halna Voice Diary Client Debug Log\n"
            f"# received_at: {ts_now.isoformat(timespec='seconds')}\n"
            f"# app_version: {app_version}\n"
            f"# device: {device_model} (Android {android_version})\n"
            f"# entries: {entry_count_int}\n"
            + (f"# note: {note}\n" if note else "")
            + "\n"
        )
        content_bytes = (header + sanitized + "\n").encode("utf-8", errors="replace")

        def _save_log() -> str:
            log_dir = settings.data_dir / "client_logs"
            private_dir(log_dir)
            target = log_dir / fname
            atomic_write(target, content_bytes, mode=0o600)
            existing = sorted(log_dir.glob("phone_*.log"), key=lambda p: p.stat().st_mtime, reverse=True)
            for stale in existing[20:]:
                stale.unlink(missing_ok=True)
            return fname

        saved_name = await run_in_threadpool(_save_log)
        log.info("Saved encrypted client debug log: %s (%d bytes, %d entries)", saved_name, len(content_bytes), entry_count_int)
        return reply(
            request,
            {
                "saved": True,
                "filename": saved_name,
                "bytes": len(content_bytes),
                "entries": entry_count_int,
                "received_at": ts_now.isoformat(timespec="seconds"),
            },
            201,
        )

    app.include_router(recordings)
    app.include_router(coach)
    app.include_router(summaries)
    app.include_router(life_router)
    app.include_router(debug_router)
    return app
