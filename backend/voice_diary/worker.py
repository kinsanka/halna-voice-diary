import logging
import threading
import time
from datetime import datetime, timedelta

from .captioner import Captioner, CaptionError
from .config import SHANGHAI, Settings
from .diary import Diary
from .storage import Store, now
from .crypto import json_bytes

log = logging.getLogger(__name__)


class Worker:
    def __init__(self, settings: Settings, store: Store, captioner: Captioner):
        self.settings = settings
        self.store = store
        self.captioner = captioner
        self.diary = Diary(settings.vault, settings.data_dir / "diary.lock")
        self.wake = threading.Event()
        self.stop = threading.Event()
        self._last_summary_check = 0.0
        self._last_retry_check = 0.0
        self.thread = threading.Thread(target=self.run, name="voice-diary-worker")

    def run(self) -> None:
        while not self.stop.is_set():
            try:
                if self.sync_one() or self.transcribe_one():
                    continue
                if self.maybe_requeue_failed() > 0:
                    continue
                self.maybe_generate_yesterday_summary()
            except Exception as error:
                log.error("Worker operation failed (%s)", type(error).__name__)
            self.wake.wait(2)
            self.wake.clear()

    def maybe_requeue_failed(self) -> int:
        now_mono = time.monotonic()
        if now_mono - self._last_retry_check < 60.0:
            return 0
        self._last_retry_check = now_mono
        count = self.store.requeue_due_failed(
            key_available=bool(self.settings.captioner_key()),
            model=self.settings.model,
            interval_seconds=1800,
        )
        if count > 0:
            log.info("Auto-requeued %d failed recording(s) for retry", count)
        return count

    def generate_daily_summary(self, local_date: str, *, force: bool = False) -> dict | None:
        if not force and self.store.has_daily_summary(local_date):
            return self.store.get_daily_summary(local_date)
        context = self.store.collect_day_context(local_date)
        if not force and not context["has_activity"]:
            return None
        summary_doc = self.captioner.generate_daily_summary(
            local_date, context, self.settings.captioner_key(),
        )
        paths, _ = self.diary.sync_daily_summary(local_date, summary_doc)
        saved = self.store.save_daily_summary(local_date, summary_doc, paths)
        try:
            self.diary.sync_clarifications_board(self.store.list_open_clarifications(limit=50))
        except Exception:
            pass
        return saved

    def maybe_generate_yesterday_summary(self) -> bool:
        now_mono = time.monotonic()
        if now_mono - self._last_summary_check < 60.0:
            return False
        self._last_summary_check = now_mono
        now_dt = datetime.now(SHANGHAI)
        if now_dt.hour == 0 and now_dt.minute < 2:
            return False
        yesterday = (now_dt.date() - timedelta(days=1)).isoformat()
        if self.store.has_daily_summary(yesterday):
            return False
        if self.store.day_has_pending_recordings(yesterday):
            return False
        result = self.generate_daily_summary(yesterday, force=False)
        return result is not None

    def transcribe_one(self) -> bool:
        row = self.store.claim_transcription()
        if row is None:
            return False
        try:
            key = self.settings.captioner_key()
            if not key:
                self.store.finish_transcription(row, "pending_key")
                return True
            audio = self.store.read_audio(row)
            caption = self.captioner.transcribe(
                audio, row["mime_type"], self.settings.data_dir, row["model"], key,
            )
        except CaptionError as error:
            log.warning("Recording %s transcription failed: %s", row["id"], error)
            self.store.finish_transcription(row, "failed", error=str(error))
        except Exception as error:
            log.error("Recording %s processing failed (%s)", row["id"], type(error).__name__)
            self.store.finish_transcription(row, "failed", error="Could not process stored audio")
        else:
            log.info(
                "Recording %s transcription completed (%d chars, %d segs)",
                row["id"],
                len(caption.get("transcript") or ""),
                len(caption.get("segments") or []),
            )
            self.store.finish_transcription(row, "completed", caption=caption)
            try:
                counts = self.store.apply_voice_extractions(
                    row["id"], caption, local_date=row["local_date"],
                )
                if counts.get("clarifications"):
                    self.diary.sync_clarifications_board(self.store.list_open_clarifications(limit=50))
                if any(counts.values()):
                    self.diary.sync_tasks_board(self.store.coach_overview())
            except Exception as error:
                log.error("Voice task extraction failed (%s)", type(error).__name__)
        # Gentle 2s breather between consecutive DashScope transcriptions to avoid rate-limit bursts
        self.stop.wait(2.0)
        return True

    def sync_one(self) -> bool:
        # Serialize the Markdown writes with retry and delete. The marker handles a
        # restart after either write and before SQLite commits the sync outcome.
        with self.store.transaction(write=True) as db:
            row = db.execute(
                "SELECT * FROM recordings WHERE status='completed' AND sync_pending=1 ORDER BY created_at, id LIMIT 1"
            ).fetchone()
            if row is None:
                return False
            paths, synced = [], False
            try:
                item = self.store.item(row)
                note = self.store.private_data(row)["note"]
                if self.settings.raw_to_daily:
                    paths, synced = self.diary.sync(item, note)
                else:
                    paths, synced = self.diary.sync_staging(item, note)
            except Exception as error:
                log.error("Diary sync failed (%s)", type(error).__name__)
            db.execute(
                """
                UPDATE recordings SET sync_pending=0, diary_paths=?, diary_synced=?, error_message=?, updated_at=?
                WHERE id=?
                """,
                (
                    json_bytes(paths).decode(), int(synced),
                    None if synced else "Could not sync Obsidian voice record", now(), row["id"],
                ),
            )
            return True
