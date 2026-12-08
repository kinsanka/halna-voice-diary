import json
import logging
import re
import secrets
import sqlite3
import threading
import time
from asyncio import Semaphore
from base64 import b64decode, b64encode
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
from .crypto import ALGORITHM, NOTE_AAD, OVERHEAD, Encryption, json_bytes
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
    store = Store(settings.data_dir, encryption)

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

    @recordings.post("/text")
    async def upload_text_dictation(request: Request):
        raw = await request.body()
        if len(raw) > 256 * 1024:
            raise HTTPException(413, "Text payload too large")
        body_enc = request.headers.get("x-vd-body-enc", "")
        if body_enc == ALGORITHM:
            try:
                raw = encryption.open(encryption.wire, raw)
            except (InvalidTag, ValueError):
                raise HTTPException(400, "Invalid encrypted text payload") from None
        elif body_enc or settings.require_encryption:
            raise HTTPException(415, "Send X-VD-Body-Enc: aes-256-gcm")
        try:
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError
        except (ValueError, UnicodeDecodeError):
            raise HTTPException(422, "Invalid JSON text payload") from None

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
        scene = f"语音输入 · {source_app}" if source_app else "语音输入"

        # Optional Stage-2 structured extraction (summary/todos/completed/signals)
        extracted = await run_in_threadpool(
            request.app.state.worker.captioner.extract_text_metadata,
            text,
            settings.captioner_key(),
        )
        summary = (extracted.get("summary") or "").strip() or (text[:48] + ("…" if len(text) > 48 else ""))
        caption = {
            "transcript": text,
            "summary": summary,
            "mood": "日常",
            "scene": scene,
            "speakers": ["自己"],
            "segments": [{
                "start_sec": 0.0,
                "end_sec": round(duration_ms / 1000.0, 1),
                "speaker": "自己",
                "text": text,
            }],
            "effective_notes": extracted.get("effective_notes", []),
            "unclear_items": extracted.get("unclear_items", []),
            "todos": extracted.get("todos", []),
            "completed": extracted.get("completed", []),
            "signals": extracted.get("signals", []),
        }
        metadata = {
            "client_id": client_id,
            "started_at": started_dt.isoformat(),
            "ended_at": ended_dt.isoformat(),
            "started_utc": started_dt.astimezone(UTC).isoformat().replace("+00:00", "Z"),
            "local_date": started_dt.astimezone(SHANGHAI).date().isoformat(),
            "duration_ms": duration_ms,
            "model": "voice-input-ime",
        }
        row, created = await run_in_threadpool(store.add_text_recording, metadata, caption)
        if created:
            try:
                counts = await run_in_threadpool(
                    store.apply_voice_extractions,
                    row["id"],
                    caption,
                    local_date=row["local_date"],
                )
                if counts.get("clarifications"):
                    await run_in_threadpool(
                        request.app.state.worker.diary.sync_clarifications_board,
                        store.list_open_clarifications(limit=50),
                    )
                if any(counts.values()):
                    await run_in_threadpool(
                        request.app.state.worker.diary.sync_tasks_board,
                        store.coach_overview(),
                    )
            except Exception:
                pass
            request.app.state.worker.wake.set()
        return reply(request, store.item(row), status=201 if created else 200)

    @recordings.get("/{recording_id}")
    def get_recording(request: Request, recording_id: str):
        return reply(request, store.item(find(recording_id)))

    @recordings.get("/{recording_id}/audio")
    def get_audio(request: Request, recording_id: str):
        row = find(recording_id)
        try:
            audio = store.read_audio(row)
        except FileNotFoundError:
            raise HTTPException(404, "Audio not found") from None
        if getattr(request.state, "encrypted", False):
            return encrypted_body(audio, 200, {
                **NO_STORE, "X-VD-Audio-Type": row["mime_type"], "Accept-Ranges": "none",
            })
        length = len(audio)
        selected = audio_range(request.headers.get("range"), length)
        headers = {**NO_STORE, "Accept-Ranges": "bytes"}
        if selected is None:
            start, end, status = 0, length - 1, 200
        else:
            start, end = selected
            status = 206
            headers["Content-Range"] = f"bytes {start}-{end}/{length}"
        headers["Content-Length"] = str(end - start + 1)
        return StreamingResponse(chunks(audio, start, end), status, headers, row["mime_type"])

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
        raw = await request.body()
        if len(raw) > 256 * 1024:
            raise HTTPException(413, "Usage payload too large")
        body_enc = request.headers.get("x-vd-body-enc", "")
        if body_enc == ALGORITHM:
            try:
                raw = encryption.open(encryption.wire, raw)
            except (InvalidTag, ValueError):
                raise HTTPException(400, "Invalid encrypted usage payload") from None
        elif body_enc or settings.require_encryption:
            raise HTTPException(415, "Send X-VD-Body-Enc: aes-256-gcm")
        try:
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError
        except (ValueError, UnicodeDecodeError):
            raise HTTPException(422, "Invalid JSON usage payload") from None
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
        raw = await request.body()
        answer = None
        if raw:
            if len(raw) > 16 * 1024:
                raise HTTPException(413, "Answer payload too large")
            body_enc = request.headers.get("x-vd-body-enc", "")
            if body_enc == ALGORITHM:
                try:
                    raw = encryption.open(encryption.wire, raw)
                except (InvalidTag, ValueError):
                    raise HTTPException(400, "Invalid encrypted payload") from None
            try:
                payload = json.loads(raw.decode("utf-8"))
                if isinstance(payload, dict) and isinstance(payload.get("answer"), str):
                    answer = payload["answer"]
            except (ValueError, UnicodeDecodeError):
                raise HTTPException(422, "Invalid JSON payload") from None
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

    async def read_encrypted_json(request: Request, max_bytes: int = 256 * 1024) -> dict:
        raw = await request.body()
        if len(raw) > max_bytes:
            raise HTTPException(413, "Payload too large")
        body_enc = request.headers.get("x-vd-body-enc", "")
        if body_enc == ALGORITHM:
            try:
                raw = encryption.open(encryption.wire, raw)
            except (InvalidTag, ValueError):
                raise HTTPException(400, "Invalid encrypted payload") from None
        elif body_enc or settings.require_encryption:
            raise HTTPException(415, "Send X-VD-Body-Enc: aes-256-gcm")
        try:
            payload = json.loads(raw.decode("utf-8"))
            if not isinstance(payload, dict):
                raise ValueError
        except (ValueError, UnicodeDecodeError):
            raise HTTPException(422, "Invalid JSON payload") from None
        return payload

    @life_router.get("/overview")
    async def life_overview(request: Request, date: str | None = None):
        if date is not None:
            validate_iso_date(date)
        doc = await run_in_threadpool(store.life_overview, date, include_weather=True)
        return reply(request, doc)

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

    app.include_router(recordings)
    app.include_router(coach)
    app.include_router(summaries)
    app.include_router(life_router)
    return app
