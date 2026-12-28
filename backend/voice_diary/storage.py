from __future__ import annotations

import fcntl
import json
import os
import sqlite3
from contextlib import closing, contextmanager
from datetime import UTC, datetime
from pathlib import Path
from uuid import uuid4

from .config import SHANGHAI
from .crypto import Encryption, json_bytes
from .files import atomic_write, private_dir, sync_directory

STATUSES = ("queued", "transcribing", "completed", "pending_key", "failed")
PUBLIC_FIELDS = (
    "id", "client_id", "started_at", "ended_at", "duration_ms", "file_size_bytes",
    "mime_type", "status", "model", "error_message", "created_at", "updated_at",
)
EMPTY_CAPTION = {
    "transcript": None, "summary": None, "mood": None, "scene": None,
    "speakers": [], "segments": [], "effective_notes": [], "unclear_items": [], "usage": None,
}

SCHEMA = """
CREATE TABLE IF NOT EXISTS recordings (
    id TEXT PRIMARY KEY,
    client_id TEXT UNIQUE,
    started_at TEXT NOT NULL,
    ended_at TEXT NOT NULL,
    started_utc TEXT NOT NULL,
    local_date TEXT NOT NULL,
    duration_ms INTEGER NOT NULL,
    file_size_bytes INTEGER NOT NULL,
    mime_type TEXT NOT NULL,
    status TEXT NOT NULL CHECK(status IN ('queued','transcribing','completed','pending_key','failed')),
    model TEXT NOT NULL,
    private_data BLOB NOT NULL,
    diary_paths TEXT NOT NULL DEFAULT '[]',
    diary_synced INTEGER NOT NULL DEFAULT 0,
    sync_pending INTEGER NOT NULL DEFAULT 0,
    error_message TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS recordings_started ON recordings(started_utc DESC, id DESC);
CREATE INDEX IF NOT EXISTS recordings_date ON recordings(local_date, started_utc DESC, id DESC);
CREATE INDEX IF NOT EXISTS recordings_work ON recordings(status, sync_pending, created_at);

CREATE TABLE IF NOT EXISTS tasks (
    id TEXT PRIMARY KEY,
    status TEXT NOT NULL CHECK(status IN ('todo','done','cancelled')),
    willingness TEXT NOT NULL DEFAULT 'neutral' CHECK(willingness IN ('want','neutral','reluctant','avoiding')),
    due_at TEXT,
    postpone_count INTEGER NOT NULL DEFAULT 0,
    source_recording_id TEXT,
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    completed_at TEXT,
    last_nudged_at TEXT
);
CREATE INDEX IF NOT EXISTS tasks_status_updated ON tasks(status, updated_at DESC);

CREATE TABLE IF NOT EXISTS behavior_signals (
    id TEXT PRIMARY KEY,
    recording_id TEXT,
    kind TEXT NOT NULL,
    severity TEXT NOT NULL CHECK(severity IN ('low','medium','high')),
    handled INTEGER NOT NULL DEFAULT 0,
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS signals_unhandled ON behavior_signals(handled, created_at DESC);

CREATE TABLE IF NOT EXISTS coach_feedback (
    id TEXT PRIMARY KEY,
    mood TEXT NOT NULL CHECK(mood IN ('strict','annoyed','pouty','concerned','proud','calm')),
    trigger_kind TEXT NOT NULL,
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS feedback_created ON coach_feedback(created_at DESC);

CREATE TABLE IF NOT EXISTS app_usage_snapshots (
    local_date TEXT PRIMARY KEY,
    private_data BLOB NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS clarifications (
    id TEXT PRIMARY KEY,
    recording_id TEXT,
    local_date TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'open' CHECK(status IN ('open','resolved')),
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL,
    resolved_at TEXT
);
CREATE INDEX IF NOT EXISTS clarifications_status_date ON clarifications(status, local_date DESC, created_at DESC);

CREATE TABLE IF NOT EXISTS daily_summaries (
    local_date TEXT PRIMARY KEY,
    private_data BLOB NOT NULL,
    diary_paths TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS saved_places (
    id TEXT PRIMARY KEY,
    category TEXT NOT NULL DEFAULT 'custom' CHECK(category IN ('home','work','dining','custom')),
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS saved_places_cat ON saved_places(category, updated_at DESC);

CREATE TABLE IF NOT EXISTS location_pings (
    id TEXT PRIMARY KEY,
    local_date TEXT NOT NULL,
    recorded_at TEXT NOT NULL,
    recorded_utc TEXT NOT NULL,
    private_data BLOB NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS location_pings_date ON location_pings(local_date, recorded_at ASC);

CREATE TABLE IF NOT EXISTS health_snapshots (
    local_date TEXT PRIMARY KEY,
    private_data BLOB NOT NULL,
    updated_at TEXT NOT NULL
);
"""


def now() -> str:
    return datetime.now(SHANGHAI).isoformat(timespec="milliseconds")


class Store:
    def __init__(self, data_dir: Path, encryption: Encryption, audio_dir: Path | None = None):
        self.data_dir = data_dir
        self.local_audio_dir = data_dir / "audio"
        self.audio_dir = audio_dir if audio_dir is not None else self.local_audio_dir
        self.db_path = data_dir / "voice_diary.sqlite3"
        self.encryption = encryption

    @contextmanager
    def serve(self):
        private_dir(self.data_dir)
        private_dir(self.audio_dir)
        fd = os.open(self.data_dir / "server.lock", os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "r+b") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            fd = os.open(self.db_path, os.O_WRONLY | os.O_CREAT | os.O_NOFOLLOW, 0o600)
            try:
                os.fchmod(fd, 0o600)
            finally:
                os.close(fd)
            with closing(self.connect()) as db:
                mode = db.execute("PRAGMA journal_mode=WAL").fetchone()[0]
                if mode != "wal":
                    raise RuntimeError("SQLite WAL initialization failed")
                db.executescript(SCHEMA)
                db.execute(
                    "UPDATE recordings SET status='queued', updated_at=? WHERE status='transcribing'",
                    (now(),),
                )
                for day in self.audio_dir.iterdir():
                    if day.is_symlink() or not day.is_dir():
                        continue
                    for path in day.iterdir():
                        if path.name.startswith(".vd-") and path.suffix == ".tmp":
                            path.unlink()
                        elif path.suffix == ".enc" and db.execute(
                            "SELECT 1 FROM recordings WHERE id=? AND local_date=?",
                            (path.stem, day.name),
                        ).fetchone() is None:
                            path.unlink()
            yield

    def connect(self) -> sqlite3.Connection:
        db = sqlite3.connect(self.db_path, timeout=10, isolation_level=None)
        db.row_factory = sqlite3.Row
        return db

    @contextmanager
    def transaction(self, *, write: bool = False):
        with closing(self.connect()) as db:
            db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
            try:
                yield db
                db.commit()
            except BaseException:
                db.rollback()
                raise

    def audio_path(self, row: sqlite3.Row | dict) -> Path:
        primary = self.audio_dir / row["local_date"] / f"{row['id']}.enc"
        if primary.exists() or self.audio_dir == self.local_audio_dir:
            return primary
        fallback = self.local_audio_dir / row["local_date"] / f"{row['id']}.enc"
        return fallback if fallback.exists() else primary

    def private_data(self, row: sqlite3.Row) -> dict:
        return json.loads(self.encryption.open_storage("recording", row["id"], row["private_data"]))

    def item(self, row: sqlite3.Row) -> dict:
        info = {field: row[field] for field in PUBLIC_FIELDS}
        private = self.private_data(row)
        info.update((field, private.get(field, default)) for field, default in EMPTY_CAPTION.items())
        info["diary_paths"] = json.loads(row["diary_paths"])
        info["diary_synced"] = bool(row["diary_synced"])
        return info

    def add(self, audio: bytes, metadata: dict, note: str | None) -> tuple[sqlite3.Row, bool]:
        recording_id = (
            f"rec_{datetime.fromisoformat(metadata['started_at']).astimezone(SHANGHAI):%Y%m%d_%H%M%S}"
            f"_{uuid4().hex[:16]}"
        )
        stamped = now()
        encrypted_audio = self.encryption.seal_storage("audio", recording_id, audio)
        encrypted_data = self.encryption.seal_storage(
            "recording", recording_id, json_bytes({**EMPTY_CAPTION, "note": note})
        )
        values = {
            **metadata, "id": recording_id, "file_size_bytes": len(audio),
            "private_data": encrypted_data, "created_at": stamped, "updated_at": stamped,
        }
        path = self.audio_path(values)
        wrote_audio = False
        try:
            with self.transaction(write=True) as db:
                if metadata["client_id"] is not None:
                    existing = db.execute(
                        "SELECT * FROM recordings WHERE client_id=?", (metadata["client_id"],)
                    ).fetchone()
                    if existing is not None:
                        return existing, False
                db.execute(
                    """
                    INSERT INTO recordings (
                        id, client_id, started_at, ended_at, started_utc, local_date, duration_ms,
                        file_size_bytes, mime_type, status, model, private_data, created_at, updated_at
                    ) VALUES (
                        :id, :client_id, :started_at, :ended_at, :started_utc, :local_date, :duration_ms,
                        :file_size_bytes, :mime_type, :status, :model, :private_data, :created_at, :updated_at
                    )
                    """,
                    values,
                )
                new_day = not path.parent.exists()
                private_dir(path.parent)
                if new_day:
                    sync_directory(self.audio_dir)
                wrote_audio = True
                atomic_write(path, encrypted_audio)
                row = self.find_in(db, recording_id)
            return row, True
        except BaseException:
            if wrote_audio:
                path.unlink(missing_ok=True)
            raise

    @staticmethod
    def _dictation_seg_label(started_iso: str, source_app: str) -> str:
        try:
            hhmm = datetime.fromisoformat(started_iso).astimezone(SHANGHAI).strftime("%H:%M")
        except ValueError:
            hhmm = ""
        app = (source_app or "").strip()
        if hhmm and app:
            return f"{hhmm} · {app}"
        if hhmm:
            return f"{hhmm} · 语音输入"
        return f"语音输入 · {app}" if app else "语音输入"

    @staticmethod
    def _dictation_scene(apps: list[str]) -> str:
        unique: list[str] = []
        for a in apps:
            cleaned = (a or "").strip()
            if cleaned and cleaned not in unique:
                unique.append(cleaned)
        if not unique:
            return "语音输入"
        if len(unique) <= 3:
            return "语音输入 · " + " / ".join(unique)
        return f"语音输入 · {' / '.join(unique[:2])} 等{len(unique)}个应用"

    @staticmethod
    def _dictation_summary(segments: list[dict]) -> str:
        count = len(segments)
        if count <= 1:
            raw = (segments[0].get("text", "") if segments else "").strip()
            return raw[:36] + ("…" if len(raw) > 36 else "")
        return f"语音输入合集 · 共 {count} 条"

    @staticmethod
    def _dictation_transcript(segments: list[dict]) -> str:
        valid = [s for s in segments if (s.get("text") or "").strip()]
        if not valid:
            return ""
        if len(valid) == 1:
            return valid[0]["text"].strip()
        return "\n".join(
            f"[{s.get('speaker') or '语音输入'}] {s['text'].strip()}"
            for s in valid
        )

    def add_or_merge_text_recording(
        self,
        metadata: dict,
        text: str,
        source_app: str = "",
        note: str | None = None,
    ) -> tuple[sqlite3.Row, bool, bool]:
        """Store voice-input dictation directly with zero LLM calls, merging consecutive
        text-only entries on the same day into one window whenever no audio recording
        occurred between them. Returns (row, created, changed)."""
        cleaned_text = text.strip()
        cleaned_app = (source_app or "").strip()[:48]
        client_id = metadata.get("client_id")
        stamped = now()

        with self.transaction(write=True) as db:
            # 1) Idempotency: direct client_id match or already merged into a text row today
            if client_id is not None:
                existing = db.execute(
                    "SELECT * FROM recordings WHERE client_id=?", (client_id,)
                ).fetchone()
                if existing is not None:
                    return existing, False, False
                day_text_rows = db.execute(
                    "SELECT * FROM recordings WHERE local_date=? AND mime_type='text/plain' ORDER BY started_utc DESC, id DESC LIMIT 30",
                    (metadata["local_date"],),
                ).fetchall()
                for trow in day_text_rows:
                    pdata = self.private_data(trow)
                    if client_id in (pdata.get("merged_client_ids") or []):
                        return trow, False, False

            # 2) Check the immediately preceding recording on the same day (<= started_utc)
            prev = db.execute(
                """
                SELECT * FROM recordings
                WHERE local_date=? AND started_utc <= ?
                ORDER BY started_utc DESC, id DESC
                LIMIT 1
                """,
                (metadata["local_date"], metadata["started_utc"]),
            ).fetchone()

            if prev is not None and prev["mime_type"] == "text/plain" and prev["status"] == "completed":
                private = self.private_data(prev)
                segments = list(private.get("segments") or [])
                prev_apps = list(private.get("merged_apps") or [])
                if not prev_apps:
                    prev_scene = str(private.get("scene") or "")
                    if prev_scene.startswith("语音输入 · "):
                        prev_apps = [p.strip() for p in prev_scene[len("语音输入 · "):].split("/") if p.strip()]
                # Normalize legacy single segment label if it only said "自己"
                if len(segments) == 1 and segments[0].get("speaker") in ("", "自己"):
                    first_app = prev_apps[0] if prev_apps else ""
                    segments[0] = {
                        **segments[0],
                        "speaker": self._dictation_seg_label(prev["started_at"], first_app),
                    }
                if cleaned_app:
                    prev_apps.append(cleaned_app)

                base_started = datetime.fromisoformat(prev["started_at"]).astimezone(SHANGHAI)
                new_started = datetime.fromisoformat(metadata["started_at"]).astimezone(SHANGHAI)
                new_ended = datetime.fromisoformat(metadata["ended_at"]).astimezone(SHANGHAI)
                prev_ended = datetime.fromisoformat(prev["ended_at"]).astimezone(SHANGHAI)
                final_ended = max(prev_ended, new_ended)
                final_duration_ms = max(1000, int((final_ended - base_started).total_seconds() * 1000))

                seg_start = max(0.0, round((new_started - base_started).total_seconds(), 1))
                seg_end = max(seg_start, round((new_ended - base_started).total_seconds(), 1))
                segments.append({
                    "start_sec": seg_start,
                    "end_sec": seg_end,
                    "speaker": self._dictation_seg_label(metadata["started_at"], cleaned_app),
                    "text": cleaned_text,
                })

                merged_cids = list(private.get("merged_client_ids") or [])
                if prev["client_id"] and prev["client_id"] not in merged_cids:
                    merged_cids.append(prev["client_id"])
                if client_id and client_id not in merged_cids:
                    merged_cids.append(client_id)

                private.update({
                    "transcript": self._dictation_transcript(segments),
                    "summary": self._dictation_summary(segments),
                    "mood": private.get("mood") or "日常",
                    "scene": self._dictation_scene(prev_apps),
                    "speakers": ["自己"],
                    "segments": segments,
                    "merged_client_ids": merged_cids,
                    "merged_apps": prev_apps,
                })
                if note:
                    prev_note = (private.get("note") or "").strip()
                    private["note"] = f"{prev_note}\n{note}".strip() if prev_note else note

                encrypted_data = self.encryption.seal_storage(
                    "recording", prev["id"], json_bytes(private)
                )
                db.execute(
                    """
                    UPDATE recordings
                    SET ended_at=?, duration_ms=?, private_data=?, sync_pending=1, diary_synced=0, updated_at=?
                    WHERE id=?
                    """,
                    (final_ended.isoformat(), final_duration_ms, encrypted_data, stamped, prev["id"]),
                )
                return self.find_in(db, prev["id"]), False, True

            # 3) No preceding text-only window (first entry today or an audio recording occurred in between)
            recording_id = (
                f"rec_{datetime.fromisoformat(metadata['started_at']).astimezone(SHANGHAI):%Y%m%d_%H%M%S}"
                f"_{uuid4().hex[:16]}"
            )
            seg_duration = round(max(1000, int(metadata.get("duration_ms") or 1000)) / 1000.0, 1)
            segments = [{
                "start_sec": 0.0,
                "end_sec": seg_duration,
                "speaker": self._dictation_seg_label(metadata["started_at"], cleaned_app),
                "text": cleaned_text,
            }]
            apps = [cleaned_app] if cleaned_app else []
            private = {
                **EMPTY_CAPTION,
                "transcript": self._dictation_transcript(segments),
                "summary": self._dictation_summary(segments),
                "mood": "日常",
                "scene": self._dictation_scene(apps),
                "speakers": ["自己"],
                "segments": segments,
                "note": note,
                "merged_client_ids": [client_id] if client_id else [],
                "merged_apps": apps,
            }
            encrypted_data = self.encryption.seal_storage(
                "recording", recording_id, json_bytes(private)
            )
            values = {
                **metadata,
                "id": recording_id,
                "file_size_bytes": 0,
                "mime_type": "text/plain",
                "status": "completed",
                "model": metadata.get("model") or "voice-input-ime",
                "private_data": encrypted_data,
                "created_at": stamped,
                "updated_at": stamped,
            }
            db.execute(
                """
                INSERT INTO recordings (
                    id, client_id, started_at, ended_at, started_utc, local_date, duration_ms,
                    file_size_bytes, mime_type, status, model, private_data, sync_pending, created_at, updated_at
                ) VALUES (
                    :id, :client_id, :started_at, :ended_at, :started_utc, :local_date, :duration_ms,
                    :file_size_bytes, :mime_type, :status, :model, :private_data, 1, :created_at, :updated_at
                )
                """,
                values,
            )
            row = self.find_in(db, recording_id)
        return row, True, True

    def add_text_recording(self, metadata: dict, caption: dict, note: str | None = None) -> tuple[sqlite3.Row, bool]:
        """Store a text-only voice-input dictation record directly as completed + sync_pending=1."""
        recording_id = (
            f"rec_{datetime.fromisoformat(metadata['started_at']).astimezone(SHANGHAI):%Y%m%d_%H%M%S}"
            f"_{uuid4().hex[:16]}"
        )
        stamped = now()
        merged_caption = {**EMPTY_CAPTION, **caption, "note": note}
        encrypted_data = self.encryption.seal_storage(
            "recording", recording_id, json_bytes(merged_caption)
        )
        values = {
            **metadata,
            "id": recording_id,
            "file_size_bytes": 0,
            "mime_type": "text/plain",
            "status": "completed",
            "model": metadata.get("model") or "voice-input-ime",
            "private_data": encrypted_data,
            "created_at": stamped,
            "updated_at": stamped,
        }
        with self.transaction(write=True) as db:
            if metadata.get("client_id") is not None:
                existing = db.execute(
                    "SELECT * FROM recordings WHERE client_id=?", (metadata["client_id"],)
                ).fetchone()
                if existing is not None:
                    return existing, False
            db.execute(
                """
                INSERT INTO recordings (
                    id, client_id, started_at, ended_at, started_utc, local_date, duration_ms,
                    file_size_bytes, mime_type, status, model, private_data, sync_pending, created_at, updated_at
                ) VALUES (
                    :id, :client_id, :started_at, :ended_at, :started_utc, :local_date, :duration_ms,
                    :file_size_bytes, :mime_type, :status, :model, :private_data, 1, :created_at, :updated_at
                )
                """,
                values,
            )
            row = self.find_in(db, recording_id)
        return row, True

    @staticmethod
    def find_in(db: sqlite3.Connection, recording_id: str) -> sqlite3.Row | None:
        return db.execute("SELECT * FROM recordings WHERE id=?", (recording_id,)).fetchone()

    def find(self, recording_id: str) -> sqlite3.Row | None:
        with closing(self.connect()) as db:
            return self.find_in(db, recording_id)

    def list(self, limit: int, offset: int, date: str | None, status: str | None):
        filters, parameters = [], []
        if date is not None:
            filters.append("local_date=?")
            parameters.append(date)
        if status is not None:
            filters.append("status=?")
            parameters.append(status)
        where = " WHERE " + " AND ".join(filters) if filters else ""
        with self.transaction() as db:
            total = db.execute("SELECT count(*) FROM recordings" + where, parameters).fetchone()[0]
            rows = db.execute(
                "SELECT * FROM recordings" + where + " ORDER BY started_utc DESC, id DESC LIMIT ? OFFSET ?",
                (*parameters, limit, offset),
            ).fetchall()
        return {"items": [self.item(row) for row in rows], "total": total}

    def read_audio(self, row: sqlite3.Row) -> bytes:
        envelope = self.audio_path(row).read_bytes()
        return self.encryption.open_storage("audio", row["id"], envelope)

    def retry(self, recording_id: str, key_available: bool, model: str) -> sqlite3.Row | None:
        with self.transaction(write=True) as db:
            row = self.find_in(db, recording_id)
            if row is None:
                return None
            if row["status"] in {"failed", "pending_key"}:
                private = self.private_data(row)
                private["auto_retry_count"] = 0
                sealed = self.encryption.seal_storage("recording", recording_id, json_bytes(private))
                db.execute(
                    """
                    UPDATE recordings SET status=?, model=?, private_data=?, error_message=NULL, updated_at=? WHERE id=?
                    """,
                    ("queued" if key_available else "pending_key", model, sealed, now(), recording_id),
                )
            elif row["status"] == "completed" and not row["diary_synced"]:
                db.execute(
                    "UPDATE recordings SET sync_pending=1, error_message=NULL, updated_at=? WHERE id=?",
                    (now(), recording_id),
                )
            return self.find_in(db, recording_id)

    def requeue_due_failed(
        self,
        *,
        key_available: bool,
        model: str,
        interval_seconds: int = 1800,
        max_auto_retries: int = 12,
        max_age_hours: int = 48,
    ) -> int:
        """Automatically re-queue failed audio recordings every `interval_seconds` (default 30 min)
        up to `max_auto_retries` attempts within `max_age_hours` of creation."""
        if not key_available:
            return 0
        now_dt = datetime.now(SHANGHAI)
        stamped = now_dt.isoformat(timespec="milliseconds")
        requeued = 0
        with self.transaction(write=True) as db:
            rows = db.execute(
                """
                SELECT * FROM recordings
                WHERE status='failed' AND mime_type != 'text/plain'
                ORDER BY updated_at ASC, id ASC
                LIMIT 20
                """
            ).fetchall()
            for row in rows:
                try:
                    updated_dt = datetime.fromisoformat(row["updated_at"]).astimezone(SHANGHAI)
                    created_dt = datetime.fromisoformat(row["created_at"]).astimezone(SHANGHAI)
                except ValueError:
                    continue
                if (now_dt - updated_dt).total_seconds() < interval_seconds:
                    continue
                if (now_dt - created_dt).total_seconds() > max_age_hours * 3600:
                    continue
                private = self.private_data(row)
                attempts = int(private.get("auto_retry_count") or 0)
                err_low = str(row["error_message"] or "").lower()
                cap = 3 if "inappropriate-content" in err_low else max_auto_retries
                if attempts >= cap:
                    continue
                private["auto_retry_count"] = attempts + 1
                sealed = self.encryption.seal_storage("recording", row["id"], json_bytes(private))
                db.execute(
                    """
                    UPDATE recordings
                    SET status='queued', model=?, private_data=?, error_message=NULL, updated_at=?
                    WHERE id=? AND status='failed'
                    """,
                    (model, sealed, stamped, row["id"]),
                )
                requeued += 1
        return requeued

    def claim_transcription(self) -> sqlite3.Row | None:
        with self.transaction(write=True) as db:
            row = db.execute(
                "SELECT * FROM recordings WHERE status='queued' ORDER BY created_at, id LIMIT 1"
            ).fetchone()
            if row is not None:
                db.execute(
                    "UPDATE recordings SET status='transcribing', updated_at=? WHERE id=?",
                    (now(), row["id"]),
                )
            return row

    def finish_transcription(
        self, row: sqlite3.Row, status: str, *, caption: dict | None = None, error: str | None = None
    ) -> None:
        private_data = row["private_data"]
        if caption is not None:
            private = self.private_data(row)
            private.update(caption)
            private_data = self.encryption.seal_storage("recording", row["id"], json_bytes(private))
        with self.transaction(write=True) as db:
            db.execute(
                """
                UPDATE recordings SET status=?, private_data=?, sync_pending=?, error_message=?, updated_at=?
                WHERE id=? AND status='transcribing'
                """,
                (status, private_data, int(caption is not None), error, now(), row["id"]),
            )

    def delete(self, recording_id: str) -> bool:
        with self.transaction(write=True) as db:
            row = self.find_in(db, recording_id)
            if row is None:
                return False
            db.execute("DELETE FROM recordings WHERE id=?", (recording_id,))
        path = self.audio_path(row)
        path.unlink(missing_ok=True)
        if path.parent.is_dir():
            sync_directory(path.parent)
        return True

    # ---- Voice-extracted Tasks, Signals, and Haruna Coach Feedback ----

    def ensure_coach_schema(self) -> None:
        with closing(self.connect()) as db:
            db.executescript(SCHEMA)

    def _task_item(self, row: sqlite3.Row) -> dict:
        private = json.loads(self.encryption.open_storage("task", row["id"], row["private_data"]))
        due_at = row["due_at"]
        overdue = False
        if row["status"] == "todo" and due_at:
            try:
                dt = datetime.fromisoformat(due_at)
                if dt.tzinfo is None:
                    dt = dt.replace(tzinfo=SHANGHAI)
                overdue = dt < datetime.now(SHANGHAI)
            except ValueError:
                overdue = False
        return {
            "id": row["id"],
            "title": private.get("title", ""),
            "reason": private.get("reason"),
            "completion_note": private.get("completion_note"),
            "status": row["status"],
            "willingness": row["willingness"],
            "due_at": due_at,
            "overdue": overdue,
            "postpone_count": row["postpone_count"],
            "source_recording_id": row["source_recording_id"],
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
            "completed_at": row["completed_at"],
            "last_nudged_at": row["last_nudged_at"],
        }

    def _signal_item(self, row: sqlite3.Row) -> dict:
        private = json.loads(self.encryption.open_storage("signal", row["id"], row["private_data"]))
        return {
            "id": row["id"],
            "recording_id": row["recording_id"],
            "kind": row["kind"],
            "severity": row["severity"],
            "handled": bool(row["handled"]),
            "summary": private.get("summary", ""),
            "transcript_excerpt": private.get("transcript_excerpt", ""),
            "created_at": row["created_at"],
        }

    def _feedback_item(self, row: sqlite3.Row) -> dict:
        private = json.loads(self.encryption.open_storage("feedback", row["id"], row["private_data"]))
        return {
            "id": row["id"],
            "mood": row["mood"],
            "trigger_kind": row["trigger_kind"],
            "title": private.get("title", ""),
            "message": private.get("message", ""),
            "related_task_ids": private.get("related_task_ids", []),
            "created_at": row["created_at"],
        }

    @staticmethod
    def _title_matches(a: str, b: str) -> bool:
        na = "".join(ch for ch in a.lower() if ch.isalnum() or "\u4e00" <= ch <= "\u9fff")
        nb = "".join(ch for ch in b.lower() if ch.isalnum() or "\u4e00" <= ch <= "\u9fff")
        if not na or not nb:
            return False
        if na == nb or na in nb or nb in na:
            return True
        set_a, set_b = set(na), set(nb)
        overlap = len(set_a & set_b) / max(1, min(len(set_a), len(set_b)))
        return overlap >= 0.68

    @staticmethod
    def _clean_due_at(value: str | None) -> str | None:
        if not value:
            return None
        try:
            dt = datetime.fromisoformat(value)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=SHANGHAI)
            return dt.astimezone(SHANGHAI).isoformat(timespec="seconds")
        except ValueError:
            return None

    def apply_voice_extractions(self, recording_id: str, caption: dict, local_date: str | None = None) -> dict:
        """Apply voice-extracted todos, completed items, behavioral signals, and unclear clarifications atomically."""
        todos_in = caption.get("todos") or []
        completed_in = caption.get("completed") or []
        signals_in = caption.get("signals") or []
        unclear_in = caption.get("unclear_items") or []
        transcript_excerpt = (caption.get("transcript") or caption.get("summary") or "")[:240]
        stamped = now()
        target_date = (local_date or stamped)[:10]
        counts = {"added": 0, "updated": 0, "completed": 0, "signals": 0, "clarifications": 0}

        with self.transaction(write=True) as db:
            open_rows = db.execute("SELECT * FROM tasks WHERE status='todo' ORDER BY updated_at DESC").fetchall()
            open_tasks = [(row, self._task_item(row)) for row in open_rows]

            # 1) Apply completed items first (auto-check matching open todos, or log standalone done)
            for item in completed_in:
                title = (item.get("title") or "").strip()
                if not title:
                    continue
                note = item.get("note")
                matched = next(((r, t) for r, t in open_tasks if self._title_matches(t["title"], title)), None)
                if matched is not None:
                    row, t = matched
                    priv = {"title": t["title"], "reason": t["reason"], "completion_note": note}
                    enc = self.encryption.seal_storage("task", row["id"], json_bytes(priv))
                    db.execute(
                        "UPDATE tasks SET status='done', private_data=?, completed_at=?, updated_at=? WHERE id=?",
                        (enc, stamped, stamped, row["id"]),
                    )
                    open_tasks = [(r, it) for r, it in open_tasks if r["id"] != row["id"]]
                else:
                    tid = f"tsk_{uuid4().hex[:14]}"
                    priv = {"title": title, "reason": None, "completion_note": note}
                    enc = self.encryption.seal_storage("task", tid, json_bytes(priv))
                    db.execute(
                        """
                        INSERT INTO tasks (
                            id, status, willingness, due_at, postpone_count, source_recording_id,
                            private_data, created_at, updated_at, completed_at
                        ) VALUES (?, 'done', 'want', NULL, 0, ?, ?, ?, ?, ?)
                        """,
                        (tid, recording_id, enc, stamped, stamped, stamped),
                    )
                counts["completed"] += 1

            # 2) Apply todos (add / postpone / update willingness / cancel)
            for item in todos_in:
                title = (item.get("title") or "").strip()
                if not title:
                    continue
                action = item.get("action") or "add"
                willingness = item.get("willingness") or "neutral"
                due_at = self._clean_due_at(item.get("due_at"))
                reason = item.get("reason")
                matched = next(((r, t) for r, t in open_tasks if self._title_matches(t["title"], title)), None)

                if action == "cancel":
                    if matched is not None:
                        row, _ = matched
                        db.execute("UPDATE tasks SET status='cancelled', updated_at=? WHERE id=?", (stamped, row["id"]))
                        open_tasks = [(r, it) for r, it in open_tasks if r["id"] != row["id"]]
                        counts["updated"] += 1
                    continue

                if matched is not None:
                    row, t = matched
                    postponed = row["postpone_count"] + (1 if action == "postpone" or willingness in {"avoiding", "reluctant"} else 0)
                    new_due = due_at or row["due_at"]
                    new_reason = reason or t["reason"]
                    priv = {"title": t["title"], "reason": new_reason, "completion_note": t["completion_note"]}
                    enc = self.encryption.seal_storage("task", row["id"], json_bytes(priv))
                    db.execute(
                        """
                        UPDATE tasks SET willingness=?, due_at=?, postpone_count=?, private_data=?, updated_at=?
                        WHERE id=?
                        """,
                        (willingness, new_due, postponed, enc, stamped, row["id"]),
                    )
                    counts["updated"] += 1
                else:
                    tid = f"tsk_{uuid4().hex[:14]}"
                    priv = {"title": title, "reason": reason, "completion_note": None}
                    enc = self.encryption.seal_storage("task", tid, json_bytes(priv))
                    postponed = 1 if action == "postpone" else 0
                    db.execute(
                        """
                        INSERT INTO tasks (
                            id, status, willingness, due_at, postpone_count, source_recording_id,
                            private_data, created_at, updated_at
                        ) VALUES (?, 'todo', ?, ?, ?, ?, ?, ?, ?)
                        """,
                        (tid, willingness, due_at, postponed, recording_id, enc, stamped, stamped),
                    )
                    counts["added"] += 1

            # 3) Record behavioral / anomaly signals
            for sig in signals_in:
                summary = (sig.get("summary") or "").strip()
                if not summary:
                    continue
                sid = f"sig_{uuid4().hex[:14]}"
                priv = {"summary": summary, "transcript_excerpt": transcript_excerpt}
                enc = self.encryption.seal_storage("signal", sid, json_bytes(priv))
                db.execute(
                    """
                    INSERT INTO behavior_signals (id, recording_id, kind, severity, handled, private_data, created_at)
                    VALUES (?, ?, ?, ?, 0, ?, ?)
                    """,
                    (sid, recording_id, sig.get("kind") or "other", sig.get("severity") or "medium", enc, stamped),
                )
                counts["signals"] += 1

            # 4) Record unclear / incomplete voice statements to ask the user later
            for item in unclear_in:
                if not isinstance(item, dict):
                    continue
                question = (item.get("question") or "").strip()
                quote = (item.get("quote") or "").strip()
                if not question:
                    continue
                cid = f"clr_{uuid4().hex[:14]}"
                priv = {"quote": quote[:200], "question": question[:240], "answer": None}
                enc = self.encryption.seal_storage("clarification", cid, json_bytes(priv))
                db.execute(
                    """
                    INSERT INTO clarifications (id, recording_id, local_date, status, private_data, created_at)
                    VALUES (?, ?, ?, 'open', ?, ?)
                    """,
                    (cid, recording_id, target_date, enc, stamped),
                )
                counts["clarifications"] += 1

        return counts

    def coach_overview(self, limit_done: int = 40, limit_feedback: int = 10) -> dict:
        today = datetime.now(SHANGHAI).date().isoformat()
        with self.transaction() as db:
            todo_rows = db.execute(
                "SELECT * FROM tasks WHERE status='todo' ORDER BY CASE WHEN due_at IS NULL THEN 1 ELSE 0 END, due_at ASC, updated_at DESC LIMIT 100"
            ).fetchall()
            done_rows = db.execute(
                "SELECT * FROM tasks WHERE status='done' ORDER BY COALESCE(completed_at, updated_at) DESC LIMIT ?",
                (limit_done,),
            ).fetchall()
            fb_rows = db.execute(
                "SELECT * FROM coach_feedback ORDER BY created_at DESC LIMIT ?",
                (limit_feedback,),
            ).fetchall()

        todos = [self._task_item(r) for r in todo_rows]
        done = [self._task_item(r) for r in done_rows]
        feedback = [self._feedback_item(r) for r in fb_rows]
        done_today = sum(1 for item in done if (item.get("completed_at") or "").startswith(today))
        return {
            "todos": todos,
            "done": done,
            "latest_feedback": feedback[0] if feedback else None,
            "recent_feedback": feedback,
            "usage_today": self.latest_usage_snapshot(today),
            "life_today": self.life_overview(today, include_weather=True),
            "health_history_30d": self.list_health_history(days=30, include_samples=False),
            "open_clarifications": self.list_open_clarifications(limit=20),
            "stats": {
                "todo_count": len(todos),
                "done_today": done_today,
                "overdue_count": sum(1 for t in todos if t["overdue"]),
                "avoiding_count": sum(1 for t in todos if t["willingness"] in {"avoiding", "reluctant"}),
                "want_count": sum(1 for t in todos if t["willingness"] == "want"),
            },
        }

    def save_usage_snapshot(self, payload: dict) -> dict:
        today = (payload.get("date") or datetime.now(SHANGHAI).date().isoformat())[:10]
        stamped = now()
        raw_apps = payload.get("apps") or []
        apps = []
        for item in raw_apps[:30]:
            if not isinstance(item, dict):
                continue
            pkg = str(item.get("package") or "").strip()[:160]
            label = str(item.get("label") or pkg).strip()[:100]
            if not pkg and not label:
                continue
            total_min = max(0, int(item.get("total_minutes") or 0))
            recent_min = max(0, int(item.get("recent_minutes") or 0))
            if total_min <= 0 and recent_min <= 0:
                continue
            apps.append({
                "package": pkg,
                "label": label,
                "total_minutes": total_min,
                "recent_minutes": recent_min,
                "last_used_at": str(item.get("last_used_at") or "")[:32],
            })
        apps.sort(key=lambda x: (x["total_minutes"], x["recent_minutes"]), reverse=True)
        total_minutes = max(int(payload.get("total_minutes") or 0), sum(a["total_minutes"] for a in apps))
        doc = {
            "date": today,
            "total_minutes": total_minutes,
            "recent_window_min": int(payload.get("recent_window_min") or 30),
            "apps": apps,
            "updated_at": stamped,
        }
        enc = self.encryption.seal_storage("usage", today, json_bytes(doc))
        with self.transaction(write=True) as db:
            db.execute(
                """
                INSERT INTO app_usage_snapshots (local_date, private_data, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(local_date) DO UPDATE SET private_data=excluded.private_data, updated_at=excluded.updated_at
                """,
                (today, enc, stamped),
            )
        return doc

    def latest_usage_snapshot(self, local_date: str | None = None) -> dict | None:
        target = local_date or datetime.now(SHANGHAI).date().isoformat()
        with self.transaction() as db:
            row = db.execute(
                "SELECT * FROM app_usage_snapshots WHERE local_date=?",
                (target,),
            ).fetchone()
        if row is None:
            return None
        return json.loads(self.encryption.open_storage("usage", row["local_date"], row["private_data"]))

    def toggle_task(self, task_id: str) -> dict | None:
        stamped = now()
        with self.transaction(write=True) as db:
            row = db.execute("SELECT * FROM tasks WHERE id=?", (task_id,)).fetchone()
            if row is None:
                return None
            new_status = "done" if row["status"] == "todo" else "todo"
            completed_at = stamped if new_status == "done" else None
            db.execute(
                "UPDATE tasks SET status=?, completed_at=?, updated_at=? WHERE id=?",
                (new_status, completed_at, stamped, task_id),
            )
            updated = db.execute("SELECT * FROM tasks WHERE id=?", (task_id,)).fetchone()
        return self._task_item(updated) if updated else None

    def delete_task(self, task_id: str) -> bool:
        with self.transaction(write=True) as db:
            cur = db.execute("DELETE FROM tasks WHERE id=?", (task_id,))
            return cur.rowcount > 0

    def list_unhandled_signals(self, limit: int = 10) -> list[dict]:
        with self.transaction() as db:
            rows = db.execute(
                "SELECT * FROM behavior_signals WHERE handled=0 ORDER BY created_at DESC LIMIT ?",
                (limit,),
            ).fetchall()
        return [self._signal_item(r) for r in rows]

    def record_coach_feedback(
        self,
        mood: str,
        trigger_kind: str,
        title: str,
        message: str,
        related_task_ids: list[str] | None = None,
        handled_signal_ids: list[str] | None = None,
    ) -> dict:
        if mood not in {"strict", "annoyed", "pouty", "concerned", "proud", "calm"}:
            mood = "strict"
        fid = f"fb_{uuid4().hex[:14]}"
        stamped = now()
        task_ids = list(related_task_ids or [])
        sig_ids = list(handled_signal_ids or [])
        priv = {"title": title.strip()[:120], "message": message.strip()[:2000], "related_task_ids": task_ids}
        enc = self.encryption.seal_storage("feedback", fid, json_bytes(priv))
        with self.transaction(write=True) as db:
            db.execute(
                "INSERT INTO coach_feedback (id, mood, trigger_kind, private_data, created_at) VALUES (?, ?, ?, ?, ?)",
                (fid, mood, trigger_kind, enc, stamped),
            )
            for tid in task_ids:
                db.execute("UPDATE tasks SET last_nudged_at=? WHERE id=?", (stamped, tid))
            for sid in sig_ids:
                db.execute("UPDATE behavior_signals SET handled=1 WHERE id=?", (sid,))
            row = db.execute("SELECT * FROM coach_feedback WHERE id=?", (fid,)).fetchone()
        return self._feedback_item(row)

    # ---- Clarifications (unclear voice points) & Daily Comprehensive Summaries ----

    def _clarification_item(self, row: sqlite3.Row) -> dict:
        private = json.loads(self.encryption.open_storage("clarification", row["id"], row["private_data"]))
        return {
            "id": row["id"],
            "recording_id": row["recording_id"],
            "local_date": row["local_date"],
            "status": row["status"],
            "quote": private.get("quote", ""),
            "question": private.get("question", ""),
            "answer": private.get("answer"),
            "created_at": row["created_at"],
            "resolved_at": row["resolved_at"],
        }

    def list_open_clarifications(self, local_date: str | None = None, limit: int = 50) -> list[dict]:
        with self.transaction() as db:
            if local_date is not None:
                rows = db.execute(
                    """
                    SELECT * FROM clarifications WHERE status='open' AND local_date=?
                    ORDER BY created_at ASC LIMIT ?
                    """,
                    (local_date, limit),
                ).fetchall()
            else:
                rows = db.execute(
                    """
                    SELECT * FROM clarifications WHERE status='open'
                    ORDER BY local_date DESC, created_at DESC LIMIT ?
                    """,
                    (limit,),
                ).fetchall()
        return [self._clarification_item(r) for r in rows]

    def resolve_clarification(self, clarification_id: str, answer: str | None = None) -> dict | None:
        stamped = now()
        with self.transaction(write=True) as db:
            row = db.execute("SELECT * FROM clarifications WHERE id=?", (clarification_id,)).fetchone()
            if row is None:
                return None
            priv = json.loads(self.encryption.open_storage("clarification", row["id"], row["private_data"]))
            if answer is not None:
                priv["answer"] = answer.strip()[:1000]
            enc = self.encryption.seal_storage("clarification", row["id"], json_bytes(priv))
            db.execute(
                "UPDATE clarifications SET status='resolved', private_data=?, resolved_at=? WHERE id=?",
                (enc, stamped, clarification_id),
            )
            updated = db.execute("SELECT * FROM clarifications WHERE id=?", (clarification_id,)).fetchone()
        return self._clarification_item(updated) if updated else None

    def day_has_pending_recordings(self, local_date: str) -> bool:
        with self.transaction() as db:
            row = db.execute(
                "SELECT 1 FROM recordings WHERE local_date=? AND status IN ('queued','transcribing') LIMIT 1",
                (local_date,),
            ).fetchone()
        return row is not None

    def collect_day_context(self, local_date: str) -> dict:
        with self.transaction() as db:
            rec_rows = db.execute(
                """
                SELECT * FROM recordings WHERE local_date=? AND status='completed'
                ORDER BY started_utc ASC, id ASC
                """,
                (local_date,),
            ).fetchall()
            todo_rows = db.execute(
                "SELECT * FROM tasks WHERE status='todo' ORDER BY updated_at DESC LIMIT 50"
            ).fetchall()
            done_rows = db.execute(
                """
                SELECT * FROM tasks WHERE status='done' AND substr(COALESCE(completed_at, updated_at), 1, 10)=?
                ORDER BY COALESCE(completed_at, updated_at) ASC LIMIT 50
                """,
                (local_date,),
            ).fetchall()
            sig_rows = db.execute(
                "SELECT * FROM behavior_signals WHERE substr(created_at, 1, 10)=? ORDER BY created_at ASC LIMIT 30",
                (local_date,),
            ).fetchall()
            clr_rows = db.execute(
                "SELECT * FROM clarifications WHERE local_date=? ORDER BY created_at ASC LIMIT 30",
                (local_date,),
            ).fetchall()

        recordings = [self.item(r) for r in rec_rows]
        usage = self.latest_usage_snapshot(local_date)
        life = self.life_overview(local_date, include_weather=False)
        open_todos = [self._task_item(r) for r in todo_rows]
        done_today = [self._task_item(r) for r in done_rows]
        signals = [self._signal_item(r) for r in sig_rows]
        clarifications = [self._clarification_item(r) for r in clr_rows]

        total_duration_ms = sum(int(r.get("duration_ms") or 0) for r in recordings)
        has_activity = bool(
            recordings or usage or done_today or signals or clarifications
            or life.get("stays") or life.get("health")
        )
        return {
            "local_date": local_date,
            "has_activity": has_activity,
            "recordings": recordings,
            "usage": usage,
            "life": life,
            "open_todos": open_todos,
            "done_today": done_today,
            "signals": signals,
            "clarifications": clarifications,
            "stats": {
                "recording_count": len(recordings),
                "recording_minutes": round(total_duration_ms / 60000.0, 1),
                "usage_total_minutes": int(usage.get("total_minutes") or 0) if isinstance(usage, dict) else 0,
                "done_count": len(done_today),
                "open_todo_count": len(open_todos),
                "clarification_count": len(clarifications),
            },
        }

    def has_daily_summary(self, local_date: str) -> bool:
        with self.transaction() as db:
            row = db.execute(
                "SELECT 1 FROM daily_summaries WHERE local_date=? LIMIT 1",
                (local_date,),
            ).fetchone()
        return row is not None

    def get_daily_summary(self, local_date: str) -> dict | None:
        with self.transaction() as db:
            row = db.execute(
                "SELECT * FROM daily_summaries WHERE local_date=?",
                (local_date,),
            ).fetchone()
        if row is None:
            return None
        doc = json.loads(self.encryption.open_storage("daily_summary", row["local_date"], row["private_data"]))
        doc["diary_paths"] = json.loads(row["diary_paths"])
        doc["created_at"] = row["created_at"]
        doc["updated_at"] = row["updated_at"]
        return doc

    def save_daily_summary(self, local_date: str, summary_doc: dict, diary_paths: list[str]) -> dict:
        stamped = now()
        enc = self.encryption.seal_storage("daily_summary", local_date, json_bytes(summary_doc))
        paths_json = json_bytes(diary_paths).decode()
        with self.transaction(write=True) as db:
            db.execute(
                """
                INSERT INTO daily_summaries (local_date, private_data, diary_paths, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(local_date) DO UPDATE SET
                    private_data=excluded.private_data,
                    diary_paths=excluded.diary_paths,
                    updated_at=excluded.updated_at
                """,
                (local_date, enc, paths_json, stamped, stamped),
            )
        return self.get_daily_summary(local_date) or {**summary_doc, "diary_paths": diary_paths}

    # ---- Location, Saved Places, Dwell Stays, Weather & Health Snapshots ----

    def _saved_place_item(self, row: sqlite3.Row) -> dict:
        priv = json.loads(self.encryption.open_storage("saved_place", row["id"], row["private_data"]))
        return {
            "id": row["id"],
            "category": row["category"],
            "name": priv.get("name", ""),
            "lat": priv.get("lat"),
            "lon": priv.get("lon"),
            "radius_m": int(priv.get("radius_m") or 250),
            "address": priv.get("address", ""),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }

    def list_saved_places(self) -> list[dict]:
        with self.transaction() as db:
            rows = db.execute(
                "SELECT * FROM saved_places ORDER BY CASE category WHEN 'home' THEN 0 WHEN 'work' THEN 1 WHEN 'dining' THEN 2 ELSE 3 END, updated_at DESC"
            ).fetchall()
        return [self._saved_place_item(r) for r in rows]

    def upsert_saved_place(self, payload: dict) -> dict:
        category = str(payload.get("category") or "custom").strip().lower()
        if category not in {"home", "work", "dining", "custom"}:
            category = "custom"
        default_names = {"home": "家", "work": "公司", "dining": "常去餐厅", "custom": "标记地点"}
        name = str(payload.get("name") or "").strip()[:40] or default_names[category]
        lat = float(payload["lat"])
        lon = float(payload["lon"])
        radius_m = max(80, min(2000, int(payload.get("radius_m") or 250)))
        address = str(payload.get("address") or "").strip()[:160]
        stamped = now()

        with self.transaction(write=True) as db:
            place_id = str(payload.get("id") or "").strip() or None
            if not place_id and category in {"home", "work"}:
                existing = db.execute(
                    "SELECT id FROM saved_places WHERE category=? ORDER BY updated_at DESC LIMIT 1",
                    (category,),
                ).fetchone()
                if existing is not None:
                    place_id = existing["id"]
            if not place_id:
                place_id = f"plc_{uuid4().hex[:12]}"
            priv = {"name": name, "lat": lat, "lon": lon, "radius_m": radius_m, "address": address}
            enc = self.encryption.seal_storage("saved_place", place_id, json_bytes(priv))
            db.execute(
                """
                INSERT INTO saved_places (id, category, private_data, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    category=excluded.category,
                    private_data=excluded.private_data,
                    updated_at=excluded.updated_at
                """,
                (place_id, category, enc, stamped, stamped),
            )
            row = db.execute("SELECT * FROM saved_places WHERE id=?", (place_id,)).fetchone()
        return self._saved_place_item(row)

    def delete_saved_place(self, place_id: str) -> bool:
        with self.transaction(write=True) as db:
            cur = db.execute("DELETE FROM saved_places WHERE id=?", (place_id,))
        return cur.rowcount > 0

    def add_location_ping(self, payload: dict) -> dict:
        from .life import match_saved_place

        lat = float(payload["lat"])
        lon = float(payload["lon"])
        recorded_raw = str(payload.get("recorded_at") or "").strip()
        if recorded_raw:
            dt = datetime.fromisoformat(recorded_raw)
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=SHANGHAI)
        else:
            dt = datetime.now(SHANGHAI)
        local_dt = dt.astimezone(SHANGHAI)
        local_date = local_dt.date().isoformat()
        recorded_iso = local_dt.isoformat(timespec="seconds")
        recorded_utc = local_dt.astimezone(UTC).isoformat(timespec="seconds").replace("+00:00", "Z")

        places = self.list_saved_places()
        matched = match_saved_place(lat, lon, places)
        priv = {
            "lat": round(lat, 6),
            "lon": round(lon, 6),
            "accuracy_m": round(float(payload["accuracy_m"]), 1) if payload.get("accuracy_m") is not None else None,
            "address": str(payload.get("address") or "").strip()[:160],
            "city": str(payload.get("city") or "").strip()[:48],
            "district": str(payload.get("district") or "").strip()[:48],
            "poi": str(payload.get("poi") or "").strip()[:64],
            "provider": str(payload.get("provider") or "").strip()[:24],
            "place_id": matched["id"] if matched else None,
            "place_name": matched["name"] if matched else "",
            "category": matched["category"] if matched else "other",
        }
        ping_id = f"loc_{local_dt:%Y%m%d_%H%M%S}_{uuid4().hex[:8]}"
        stamped = now()
        enc = self.encryption.seal_storage("location_ping", ping_id, json_bytes(priv))
        with self.transaction(write=True) as db:
            db.execute(
                """
                INSERT INTO location_pings (id, local_date, recorded_at, recorded_utc, private_data, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                (ping_id, local_date, recorded_iso, recorded_utc, enc, stamped),
            )
        return {"id": ping_id, "local_date": local_date, "recorded_at": recorded_iso, **priv}

    def list_location_pings(self, local_date: str) -> list[dict]:
        with self.transaction() as db:
            rows = db.execute(
                "SELECT * FROM location_pings WHERE local_date=? ORDER BY recorded_at ASC, id ASC",
                (local_date,),
            ).fetchall()
        out: list[dict] = []
        for r in rows:
            priv = json.loads(self.encryption.open_storage("location_ping", r["id"], r["private_data"]))
            out.append({"id": r["id"], "local_date": r["local_date"], "recorded_at": r["recorded_at"], **priv})
        return out

    def latest_location_ping(self) -> dict | None:
        with self.transaction() as db:
            row = db.execute(
                "SELECT * FROM location_pings ORDER BY recorded_utc DESC, id DESC LIMIT 1"
            ).fetchone()
        if row is None:
            return None
        priv = json.loads(self.encryption.open_storage("location_ping", row["id"], row["private_data"]))
        return {"id": row["id"], "local_date": row["local_date"], "recorded_at": row["recorded_at"], **priv}

    def save_health_snapshot(self, payload: dict) -> dict:
        local_date = str(payload.get("date") or datetime.now(SHANGHAI).date().isoformat()).strip()[:10]
        existing = self.get_health_snapshot(local_date) or {}

        def _pick_int(key: str) -> int | None:
            v = payload.get(key)
            if v is not None:
                return max(0, int(round(float(v))))
            return existing.get(key)

        def _pick_float(key: str) -> float | None:
            v = payload.get(key)
            if v is not None:
                return round(float(v), 1)
            return existing.get(key)

        # Preserve larger step count if fallback sensor temporarily reports lower after reboot
        new_steps = payload.get("steps")
        old_steps = existing.get("steps")
        if new_steps is not None:
            steps = max(0, int(round(float(new_steps))))
            if old_steps is not None and not payload.get("from_health_connect"):
                steps = max(steps, int(old_steps))
        else:
            steps = old_steps

        workouts_raw = payload.get("workouts")
        if isinstance(workouts_raw, list):
            workouts = [
                {
                    "type": str(w.get("type") or "运动")[:32],
                    "duration_minutes": max(1, int(round(float(w.get("duration_minutes") or 0)))),
                    "calories_kcal": int(round(float(w["calories_kcal"]))) if w.get("calories_kcal") is not None else None,
                    "started_at": str(w.get("started_at") or "")[:32],
                }
                for w in workouts_raw[:15]
                if isinstance(w, dict)
            ]
        else:
            workouts = existing.get("workouts") or []

        sleep_raw = payload.get("sleep")
        if isinstance(sleep_raw, dict) and sleep_raw.get("total_minutes") is not None:
            existing_sleep = existing.get("sleep") if isinstance(existing.get("sleep"), dict) else {}
            sessions_raw = sleep_raw.get("sessions")
            if isinstance(sessions_raw, list):
                sessions = [
                    {
                        "bedtime": str(s.get("bedtime") or "")[:32],
                        "wake_time": str(s.get("wake_time") or "")[:32],
                        "total_minutes": max(0, int(round(float(s.get("total_minutes") or 0)))),
                        "deep_minutes": max(0, int(round(float(s["deep_minutes"])))) if s.get("deep_minutes") is not None else None,
                        "light_minutes": max(0, int(round(float(s["light_minutes"])))) if s.get("light_minutes") is not None else None,
                        "rem_minutes": max(0, int(round(float(s["rem_minutes"])))) if s.get("rem_minutes") is not None else None,
                        "awake_minutes": max(0, int(round(float(s["awake_minutes"])))) if s.get("awake_minutes") is not None else None,
                    }
                    for s in sessions_raw[:12]
                    if isinstance(s, dict) and s.get("total_minutes") is not None
                ]
            else:
                sessions = existing_sleep.get("sessions") or []
            sleep = {
                "total_minutes": max(0, int(round(float(sleep_raw["total_minutes"])))),
                "deep_minutes": max(0, int(round(float(sleep_raw["deep_minutes"])))) if sleep_raw.get("deep_minutes") is not None else None,
                "light_minutes": max(0, int(round(float(sleep_raw["light_minutes"])))) if sleep_raw.get("light_minutes") is not None else None,
                "rem_minutes": max(0, int(round(float(sleep_raw["rem_minutes"])))) if sleep_raw.get("rem_minutes") is not None else None,
                "awake_minutes": max(0, int(round(float(sleep_raw["awake_minutes"])))) if sleep_raw.get("awake_minutes") is not None else None,
                "bedtime": str(sleep_raw.get("bedtime") or "")[:32],
                "wake_time": str(sleep_raw.get("wake_time") or "")[:32],
                "sessions": sessions,
            }
        else:
            sleep = existing.get("sleep")

        hr_raw = payload.get("heart_rate")
        if isinstance(hr_raw, dict) and any(hr_raw.get(k) is not None for k in ("latest_bpm", "avg_bpm", "min_bpm", "max_bpm", "resting_bpm")):
            existing_hr = existing.get("heart_rate") if isinstance(existing.get("heart_rate"), dict) else {}
            samples_raw = hr_raw.get("samples")
            if isinstance(samples_raw, list):
                samples = [
                    {
                        "time": str(pt.get("time") or "")[:32],
                        "bpm": int(round(float(pt["bpm"]))),
                    }
                    for pt in samples_raw[:180]
                    if isinstance(pt, dict)
                    and pt.get("time")
                    and pt.get("bpm") is not None
                    and 30 <= float(pt["bpm"]) <= 240
                ]
            else:
                samples = existing_hr.get("samples") or []
            heart_rate = {
                "latest_bpm": int(round(float(hr_raw["latest_bpm"]))) if hr_raw.get("latest_bpm") is not None else None,
                "avg_bpm": int(round(float(hr_raw["avg_bpm"]))) if hr_raw.get("avg_bpm") is not None else None,
                "min_bpm": int(round(float(hr_raw["min_bpm"]))) if hr_raw.get("min_bpm") is not None else None,
                "max_bpm": int(round(float(hr_raw["max_bpm"]))) if hr_raw.get("max_bpm") is not None else None,
                "resting_bpm": int(round(float(hr_raw["resting_bpm"]))) if hr_raw.get("resting_bpm") is not None else None,
                "measured_at": str(hr_raw.get("measured_at") or "")[:32],
                "samples": samples,
            }
        else:
            heart_rate = existing.get("heart_rate")

        clean = {
            "date": local_date,
            "steps": steps,
            "distance_km": _pick_float("distance_km"),
            "active_calories_kcal": _pick_int("active_calories_kcal"),
            "active_minutes": _pick_int("active_minutes"),
            "workouts": workouts,
            "heart_rate": heart_rate,
            "sleep": sleep,
            "source": str(payload.get("source") or existing.get("source") or "android")[:48],
        }
        stamped = now()
        enc = self.encryption.seal_storage("health_snapshot", local_date, json_bytes(clean))
        with self.transaction(write=True) as db:
            db.execute(
                """
                INSERT INTO health_snapshots (local_date, private_data, updated_at)
                VALUES (?, ?, ?)
                ON CONFLICT(local_date) DO UPDATE SET
                    private_data=excluded.private_data,
                    updated_at=excluded.updated_at
                """,
                (local_date, enc, stamped),
            )
        return {**clean, "updated_at": stamped}

    def get_health_snapshot(self, local_date: str) -> dict | None:
        with self.transaction() as db:
            row = db.execute("SELECT * FROM health_snapshots WHERE local_date=?", (local_date,)).fetchone()
        if row is None:
            return None
        priv = json.loads(self.encryption.open_storage("health_snapshot", row["local_date"], row["private_data"]))
        return {**priv, "updated_at": row["updated_at"]}

    def list_health_history(self, days: int = 14, *, include_samples: bool = False) -> list[dict]:
        limit = max(1, min(90, int(days)))
        with self.transaction() as db:
            rows = db.execute(
                "SELECT local_date, private_data, updated_at FROM health_snapshots ORDER BY local_date DESC LIMIT ?",
                (limit,),
            ).fetchall()
        items: list[dict] = []
        for row in rows:
            priv = json.loads(self.encryption.open_storage("health_snapshot", row["local_date"], row["private_data"]))
            item = {**priv, "date": priv.get("date") or row["local_date"], "updated_at": row["updated_at"]}
            if not include_samples and isinstance(item.get("heart_rate"), dict):
                hr = {k: v for k, v in item["heart_rate"].items() if k != "samples"}
                item["heart_rate"] = hr
            items.append(item)
        return items

    def life_overview(self, local_date: str | None = None, *, include_weather: bool = True, weather_transport=None) -> dict:
        from .life import compute_stays, fetch_weather, match_saved_place, summarize_place_totals

        day = local_date or datetime.now(SHANGHAI).date().isoformat()
        places = self.list_saved_places()
        pings = self.list_location_pings(day)
        stays = compute_stays(pings, places)
        place_totals = summarize_place_totals(stays)
        latest_ping = pings[-1] if pings else self.latest_location_ping()

        current_location = None
        weather = None
        if latest_ping is not None:
            lat = latest_ping.get("lat")
            lon = latest_ping.get("lon")
            matched = match_saved_place(float(lat), float(lon), places) if lat is not None and lon is not None else None
            current_location = {
                **latest_ping,
                "place_id": matched["id"] if matched else latest_ping.get("place_id"),
                "place_name": matched["name"] if matched else (latest_ping.get("place_name") or latest_ping.get("poi") or latest_ping.get("address") or latest_ping.get("district") or "未知位置"),
                "category": matched["category"] if matched else (latest_ping.get("category") or "other"),
            }
            if include_weather and lat is not None and lon is not None:
                weather = fetch_weather(float(lat), float(lon), transport=weather_transport)

        health = self.get_health_snapshot(day)
        return {
            "date": day,
            "current_location": current_location,
            "weather": weather,
            "saved_places": places,
            "stays": stays,
            "place_totals": place_totals,
            "health": health,
            "health_history": self.list_health_history(days=14, include_samples=False),
        }
