import json
from pathlib import Path
from types import SimpleNamespace

from fastapi.testclient import TestClient

from voice_diary.api import create_app
from voice_diary.captioner import parse_captioner_31_payload, parse_completion
from voice_diary.config import Settings
from voice_diary.crypto import ALGORITHM, Encryption
from voice_diary.diary import Diary
from voice_diary.storage import Store


def make_settings(tmp_path: Path) -> Settings:
    vault = tmp_path / "vault"
    (vault / "模板").mkdir(parents=True)
    (vault / "模板" / "日记模板.md").write_text("# {{date:YYYY-MM-DD dddd}}\n\n", encoding="utf-8")
    return Settings(
        token="a" * 64,
        key=b"\x11" * 32,
        data_dir=tmp_path / "data",
        vault=vault,
        env_file=tmp_path / "empty.env",
        hermes_env=tmp_path / "hermes.env",
        require_encryption=True,
    )


def test_parse_completion_extracts_todos_completed_and_signals():
    payload = {
        "choices": [{
            "message": {
                "content": json.dumps({
                    "transcript": "本来今晚八点要写周报的，但好烦不想写，先刷会手机吧；对了刚把水电费交了。",
                    "summary": "不想写周报想拖延，已交水电费",
                    "mood": "烦躁",
                    "scene": "家里",
                    "speakers": ["我"],
                    "segments": [{"start_sec": 0.0, "end_sec": 6.5, "speaker": "我", "text": "好烦不想写周报"}],
                    "todos": [{
                        "title": "写周报",
                        "due_at": "2026-12-07T20:00:00+08:00",
                        "willingness": "avoiding",
                        "reason": "觉得烦想先刷手机",
                        "action": "postpone",
                    }],
                    "completed": [{"title": "交水电费", "note": "刚处理完"}],
                    "signals": [{
                        "kind": "procrastination",
                        "severity": "high",
                        "summary": "明知八点截止仍用刷手机逃避写周报",
                    }],
                }, ensure_ascii=False)
            }
        }],
        "usage": {"prompt_tokens": 100, "completion_tokens": 80},
    }
    parsed = parse_completion(payload)
    assert len(parsed["todos"]) == 1
    assert parsed["todos"][0]["willingness"] == "avoiding"
    assert len(parsed["completed"]) == 1
    assert parsed["completed"][0]["title"] == "交水电费"
    assert len(parsed["signals"]) == 1
    assert parsed["signals"][0]["severity"] == "high"


def test_store_voice_extraction_matching_feedback_and_encrypted_api(tmp_path: Path):
    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    store = Store(settings.data_dir, enc)
    with store.serve():
        # 1) Voice adds a reluctant todo + signal
        counts = store.apply_voice_extractions("rec_1", {
            "transcript": "今晚八点要改简历，但是真的不想动",
            "todos": [{
                "title": "改简历",
                "due_at": "2026-12-07T20:00:00+08:00",
                "willingness": "avoiding",
                "reason": "不想动",
                "action": "add",
            }],
            "completed": [],
            "signals": [{"kind": "procrastination", "severity": "medium", "summary": "逃避改简历"}],
        })
        assert counts["added"] == 1
        assert counts["signals"] == 1

        # 2) Haruna records strict feedback and marks signal handled
        sigs = store.list_unhandled_signals()
        assert len(sigs) == 1
        ov = store.coach_overview()
        tid = ov["todos"][0]["id"]
        fb = store.record_coach_feedback(
            mood="annoyed",
            trigger_kind="overdue",
            title="别再找借口了",
            message="说好八点改简历的，现在还拖着？立刻打开文档先改第一段。",
            related_task_ids=[tid],
            handled_signal_ids=[sigs[0]["id"]],
        )
        assert fb["mood"] == "annoyed"
        assert store.list_unhandled_signals() == []

        # 3) Later voice says "刚把简历改完了" -> fuzzy matches and closes open todo!
        counts2 = store.apply_voice_extractions("rec_2", {
            "transcript": "终于把简历改完了",
            "todos": [],
            "completed": [{"title": "把简历改完了", "note": "总算搞定"}],
            "signals": [],
        })
        assert counts2["completed"] == 1
        ov2 = store.coach_overview()
        assert ov2["stats"]["todo_count"] == 0
        assert len(ov2["done"]) == 1
        assert ov2["done"][0]["title"] == "改简历"

        # 4) Sync Obsidian board
        diary = Diary(settings.vault, settings.data_dir / "diary.lock")
        board = diary.sync_tasks_board(ov2)
        assert board is not None
        text = Path(board).read_text(encoding="utf-8")
        assert "哈尔娜最新督促与建议" in text
        assert "改简历" in text

    # 5) Test encrypted HTTP API /api/v1/coach/overview + toggle + delete
    app = create_app(settings)
    headers = {"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM}
    with TestClient(app) as client:
        res = client.get("/api/v1/coach/overview", headers=headers)
        assert res.status_code == 200
        assert res.headers["x-vd-body-enc"] == ALGORITHM
        body = json.loads(enc.open(enc.wire, res.content))
        assert body["latest_feedback"]["mood"] == "annoyed"
        done_id = body["done"][0]["id"]

        res_toggle = client.post(f"/api/v1/coach/tasks/{done_id}/toggle", headers=headers)
        assert res_toggle.status_code == 200
        toggled = json.loads(enc.open(enc.wire, res_toggle.content))
        assert toggled["status"] == "todo"

        res_del = client.delete(f"/api/v1/coach/tasks/{done_id}", headers=headers)
        assert res_del.status_code == 200

        # 6) Encrypted app usage upload + overview readback
        usage_plain = json.dumps({
            "date": "2026-12-07",
            "total_minutes": 95,
            "recent_window_min": 30,
            "apps": [
                {"package": "com.ss.android.ugc.aweme", "label": "抖音", "total_minutes": 70, "recent_minutes": 24},
                {"package": "tv.danmaku.bili", "label": "哔哩哔哩", "total_minutes": 25, "recent_minutes": 0},
            ],
        }, ensure_ascii=False).encode("utf-8")
        usage_cipher = enc.seal(enc.wire, usage_plain)
        res_usage = client.post(
            "/api/v1/coach/usage",
            content=usage_cipher,
            headers={**headers, "X-VD-Body-Enc": ALGORITHM, "Content-Type": "application/octet-stream"},
        )
        assert res_usage.status_code == 200
        saved_usage = json.loads(enc.open(enc.wire, res_usage.content))
        assert saved_usage["apps"][0]["label"] == "抖音"
        assert saved_usage["apps"][0]["recent_minutes"] == 24


def test_parse_captioner_31_native_json():
    inner = {
        "sound_segments": [{"start_time": "00:00.00", "end_time": "00:01.20", "tag": ["敲键盘声"]}],
        "speech_segments": [
            {
                "start": "00:01.25",
                "end": "00:04.80",
                "text": "今晚十点前得把方案写完，现在有点犯懒。",
                "para": {"speech_mode": "正常说话", "speaker_index": [1], "speaker": ["青年男性"]},
            }
        ],
        "background_segments": [{"start_time": "00:00.00", "end_time": "00:05.00", "description": ["室内安静"]}],
        "speech_globals": {"speakers": ["说话人1"]},
        "global": {
            "scene": {"description": "用户在安静室内提到今晚十点前要写方案。", "topic": ["工作计划"]},
            "emotion": {"overall": ["轻微疲惫"]},
        },
    }
    doc = {"transcripts": [{"channel_id": 0, "text": json.dumps(inner, ensure_ascii=False)}]}
    parsed = parse_captioner_31_payload(doc, usage={"input_tokens": 20, "output_tokens": 180})
    assert "十点前" in parsed["transcript"]
    assert parsed["segments"][0]["start_sec"] == 1.25
    assert parsed["segments"][0]["end_sec"] == 4.8
    assert parsed["segments"][0]["speaker"] == "说话人1"
    assert parsed["mood"] == "轻微疲惫"
    assert "工作计划" in parsed["scene"]
    assert parsed["usage"]["prompt_tokens"] == 20
    assert parsed["usage"]["completion_tokens"] == 180


def test_staging_clarifications_and_daily_summary_pipeline(tmp_path: Path):
    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    store = Store(settings.data_dir, enc)
    with store.serve():
        # Save usage snapshot + unclear voice note on 2026-12-07
        store.save_usage_snapshot({
            "date": "2026-12-07",
            "total_minutes": 110,
            "apps": [
                {"package": "com.ss.android.ugc.aweme", "label": "抖音", "total_minutes": 65, "recent_minutes": 0},
                {"package": "md.obsidian", "label": "Obsidian", "total_minutes": 45, "recent_minutes": 0},
            ],
        })
        counts = store.apply_voice_extractions(
            "rec_staging_1",
            {
                "transcript": "回头把那个东西改一下，对了今天测试跑通了",
                "effective_notes": ["后端测试已跑通"],
                "unclear_items": [
                    {"quote": "回头把那个东西改一下", "question": "你提到的「那个东西」具体指哪件事？"}
                ],
                "todos": [],
                "completed": [{"title": "跑通后端测试", "note": "全过"}],
                "signals": [],
            },
            local_date="2026-12-07",
        )
        assert counts["clarifications"] == 1
        open_clrs = store.list_open_clarifications(local_date="2026-12-07")
        assert len(open_clrs) == 1
        assert "那个东西" in open_clrs[0]["question"]

        # Staging sync writes ONLY to 语音暂存, NOT main daily diary!
        diary = Diary(settings.vault, settings.data_dir / "diary.lock")
        paths, ok = diary.sync_staging(
            {
                "id": "rec_staging_1",
                "started_at": "2026-12-07T15:10:00+08:00",
                "ended_at": "2026-12-07T15:15:00+08:00",
                "summary": "测试跑通与随口计划",
                "mood": "平静",
                "scene": "书桌",
                "effective_notes": ["后端测试已跑通"],
                "unclear_items": [{"quote": "回头把那个东西改一下", "question": "具体指哪件事？"}],
                "transcript": "回头把那个东西改一下，对了今天测试跑通了",
                "segments": [],
            },
            None,
        )
        assert ok is True
        assert len(paths) == 1
        assert "语音暂存/2026-12-07.md" in paths[0]
        main_daily = settings.vault / "日志/2026/12/2026-12-07.md"
        assert not main_daily.exists()
        staging_text = Path(paths[0]).read_text(encoding="utf-8")
        assert "有效信息" in staging_text
        assert "待确认" in staging_text
        assert "<details>" in staging_text

        clr_board = diary.sync_clarifications_board(open_clrs)
        assert clr_board is not None
        assert "那个东西" in Path(clr_board).read_text(encoding="utf-8")

    # Test encrypted summary generation & clarification resolve APIs
    app = create_app(settings)
    headers = {"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM}
    with TestClient(app) as client:
        gen = client.post("/api/v1/summaries/2026-12-07/generate", headers=headers)
        assert gen.status_code == 200
        doc = json.loads(enc.open(enc.wire, gen.content))
        assert doc["local_date"] == "2026-12-07"
        assert doc["usage"]["total_minutes"] == 110
        assert len(doc["follow_up_questions"]) == 1
        assert len(doc["diary_paths"]) == 2
        main_daily = settings.vault / "日志/2026/12/2026-12-07.md"
        assert main_daily.exists()
        daily_text = main_daily.read_text(encoding="utf-8")
        assert "## 📊 每日综合总结" in daily_text
        assert "抖音" in daily_text
        assert "没说清" in daily_text

        got = client.get("/api/v1/summaries/2026-12-07", headers=headers)
        assert got.status_code == 200

        clrs_resp = client.get("/api/v1/coach/clarifications?date=2026-12-07", headers=headers)
        assert clrs_resp.status_code == 200
        clr_list = json.loads(enc.open(enc.wire, clrs_resp.content))["items"]
        assert len(clr_list) == 1

        ans_cipher = enc.seal(enc.wire, json.dumps({"answer": "是指改一下周报封面"}).encode("utf-8"))
        res_clr = client.post(
            f"/api/v1/coach/clarifications/{clr_list[0]['id']}/resolve",
            content=ans_cipher,
            headers={**headers, "X-VD-Body-Enc": ALGORITHM, "Content-Type": "application/octet-stream"},
        )
        assert res_clr.status_code == 200
        resolved = json.loads(enc.open(enc.wire, res_clr.content))
        assert resolved["status"] == "resolved"
        assert resolved["answer"] == "是指改一下周报封面"


def test_encrypted_voice_input_text_endpoint(tmp_path: Path):
    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    app = create_app(settings)
    headers = {
        "Authorization": f"Bearer {settings.token}",
        "X-VD-Accept-Enc": ALGORITHM,
        "X-VD-Body-Enc": ALGORITHM,
        "Content-Type": "application/octet-stream",
    }
    body = {
        "client_id": "dict-001",
        "started_at": "2026-12-08T09:15:00+08:00",
        "ended_at": "2026-12-08T09:15:06+08:00",
        "text": "待会儿去买两瓶牛奶顺便取快递",
        "source_app": "微信",
    }
    cipher = enc.seal(enc.wire, json.dumps(body, ensure_ascii=False).encode("utf-8"))
    with TestClient(app) as client:
        r1 = client.post("/api/v1/recordings/text", content=cipher, headers=headers)
        assert r1.status_code == 201
        d1 = json.loads(enc.open(enc.wire, r1.content))
        assert d1["status"] == "completed"
        assert d1["transcript"] == "待会儿去买两瓶牛奶顺便取快递"
        assert "微信" in d1["scene"]

        # Duplicate client_id is idempotent (HTTP 200, same id)
        r2 = client.post("/api/v1/recordings/text", content=cipher, headers=headers)
        assert r2.status_code == 200
        d2 = json.loads(enc.open(enc.wire, r2.content))
        assert d2["id"] == d1["id"]

        # Text-only dictation has no audio file -> clean 404
        ra = client.get(
            f"/api/v1/recordings/{d1['id']}/audio",
            headers={"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM},
        )
        assert ra.status_code == 404


def test_life_location_places_stays_and_health_pipeline(tmp_path: Path, monkeypatch):
    from datetime import datetime
    from voice_diary import life as life_mod
    from voice_diary.config import SHANGHAI

    today_str = datetime.now(SHANGHAI).date().isoformat()
    monkeypatch.setattr(
        life_mod,
        "fetch_weather",
        lambda lat, lon, transport=None: {
            "temperature_c": 21.5,
            "apparent_c": 20.8,
            "humidity_pct": 58,
            "wind_kmh": 9.2,
            "weather_code": 1,
            "condition": "晴间多云",
            "icon": "🌤️",
            "temp_max_c": 24.0,
            "temp_min_c": 14.0,
            "rain_probability_pct": 15,
            "advice": "昼夜温差大注意加减衣物",
            "fetched_at": f"{today_str}T10:00:00+08:00",
        },
    )

    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    app = create_app(settings)
    headers = {
        "Authorization": f"Bearer {settings.token}",
        "X-VD-Accept-Enc": ALGORITHM,
        "X-VD-Body-Enc": ALGORITHM,
        "Content-Type": "application/octet-stream",
    }

    with TestClient(app) as client:
        # 1) Save Home & Work places
        home_req = enc.seal(enc.wire, json.dumps({
            "category": "home", "name": "家", "lat": 31.2300, "lon": 121.4700, "address": "静安区XX路"
        }).encode())
        r_home = client.post("/api/v1/life/places", content=home_req, headers=headers)
        assert r_home.status_code == 200

        work_req = enc.seal(enc.wire, json.dumps({
            "category": "work", "name": "公司", "lat": 31.2400, "lon": 121.5000, "address": "浦东新区XX大厦"
        }).encode())
        r_work = client.post("/api/v1/life/places", content=work_req, headers=headers)
        assert r_work.status_code == 200

        # 2) Upload morning Home pings + noon Work ping + Health snapshot
        for rec_at, lat, lon in [
            (f"{today_str}T08:00:00+08:00", 31.2301, 121.4701),
            (f"{today_str}T09:30:00+08:00", 31.2302, 121.4700),
            (f"{today_str}T10:00:00+08:00", 31.2401, 121.5001),
        ]:
            tel = enc.seal(enc.wire, json.dumps({
                "location": {"lat": lat, "lon": lon, "recorded_at": rec_at, "address": "上海市"},
                "health": {
                    "date": today_str,
                    "steps": 6820,
                    "distance_km": 4.9,
                    "active_calories_kcal": 290,
                    "active_minutes": 42,
                    "workouts": [{"type": "户外快走", "duration_minutes": 30, "calories_kcal": 180}],
                    "heart_rate": {"latest_bpm": 74, "min_bpm": 58, "max_bpm": 118, "avg_bpm": 72, "resting_bpm": 60},
                    "sleep": {"total_minutes": 445, "deep_minutes": 95, "light_minutes": 260, "rem_minutes": 90, "bedtime": "2026-12-07T23:40:00+08:00", "wake_time": f"{today_str}T07:05:00+08:00"},
                    "from_health_connect": True,
                },
            }).encode())
            r_tel = client.post("/api/v1/life/telemetry", content=tel, headers=headers)
            assert r_tel.status_code == 200

        ov_resp = client.get(
            f"/api/v1/life/overview?date={today_str}",
            headers={"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM},
        )
        assert ov_resp.status_code == 200
        ov = json.loads(enc.open(enc.wire, ov_resp.content))
        assert ov["current_location"]["place_name"] == "公司"
        assert ov["weather"]["condition"] == "晴间多云"
        assert len(ov["stays"]) == 2
        assert ov["stays"][0]["place_name"] == "家"
        assert ov["stays"][0]["duration_minutes"] >= 90
        assert ov["health"]["steps"] == 6820
        assert ov["health"]["heart_rate"]["latest_bpm"] == 74
        assert ov["health"]["sleep"]["total_minutes"] == 445

        board = settings.vault / "Halna" / "生活记录" / "待办与状态.md"
        assert board.exists()
        text = board.read_text(encoding="utf-8")
        assert "## 今日位置与天气" in text and "晴间多云" in text
        assert "## 今日身体与健康" in text and "6820 步" in text and "74 bpm" in text and "7小时25分" in text


def test_four_digit_pairing_flow_and_lockout(tmp_path: Path):
    from base64 import b64encode

    settings = make_settings(tmp_path)
    app = create_app(settings)
    auth = {"Authorization": f"Bearer {settings.token}"}
    with TestClient(app) as client:
        # Claim before start -> 400
        assert client.post("/api/v1/pair/claim", json={"code": "1234"}).status_code == 400

        # Start pairing -> 4-digit code
        r_start = client.post("/api/v1/pair/start", headers=auth)
        assert r_start.status_code == 200
        code = r_start.json()["code"]
        assert len(code) == 4 and code.isdigit()

        # Wrong code -> 403
        wrong = f"{(int(code) + 1) % 10000:04d}"
        assert client.post("/api/v1/pair/claim", json={"code": wrong}).status_code == 403

        # Right code -> returns token & encryption_key, then burns code (single-use)
        r_ok = client.post("/api/v1/pair/claim", json={"code": code})
        assert r_ok.status_code == 200
        creds = r_ok.json()
        assert creds["token"] == settings.token
        assert creds["encryption_key"] == b64encode(settings.key).decode("ascii")
        assert client.post("/api/v1/pair/claim", json={"code": code}).status_code == 400

        # 5 wrong attempts burn the code immediately
        code2 = client.post("/api/v1/pair/start", headers=auth).json()["code"]
        wrong2 = f"{(int(code2) + 1) % 10000:04d}"
        for _ in range(4):
            assert client.post("/api/v1/pair/claim", json={"code": wrong2}).status_code == 403
        assert client.post("/api/v1/pair/claim", json={"code": wrong2}).status_code == 429
        # Even the real code is now burned
        assert client.post("/api/v1/pair/claim", json={"code": code2}).status_code == 400


def test_consecutive_voice_input_texts_merge_between_audio_with_zero_llm(tmp_path: Path, monkeypatch):
    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    app = create_app(settings)

    # Guard: LLM text extraction must NEVER be called for voice-input dictation
    def forbid_llm(*args, **kwargs):
        raise AssertionError("LLM should not be called for voice-input text")

    headers = {
        "Authorization": f"Bearer {settings.token}",
        "X-VD-Accept-Enc": ALGORITHM,
        "X-VD-Body-Enc": ALGORITHM,
        "Content-Type": "application/octet-stream",
    }

    def post_text(client, body):
        cipher = enc.seal(enc.wire, json.dumps(body, ensure_ascii=False).encode("utf-8"))
        return client.post("/api/v1/recordings/text", content=cipher, headers=headers)

    with TestClient(app) as client:
        monkeypatch.setattr(app.state.worker.captioner, "extract_text_metadata", forbid_llm)

        # 1st text -> creates a new card (201)
        r1 = post_text(client, {
            "client_id": "dict-m1",
            "started_at": "2026-12-08T18:22:00+08:00",
            "ended_at": "2026-12-08T18:22:05+08:00",
            "text": "上我看到有这个，这个管吗？",
            "source_app": "ChatGPT",
        })
        assert r1.status_code == 201
        d1 = json.loads(enc.open(enc.wire, r1.content))
        assert d1["summary"] == "上我看到有这个，这个管吗？"
        assert len(d1["segments"]) == 1

        # 2nd consecutive text (no audio in between) -> merges into d1 (200, same id & client_id!)
        r2 = post_text(client, {
            "client_id": "dict-m2",
            "started_at": "2026-12-08T18:22:30+08:00",
            "ended_at": "2026-12-08T18:22:36+08:00",
            "text": "以说我开个人版是用不到这个模型的，是吧？",
            "source_app": "ChatGPT",
        })
        assert r2.status_code == 200
        d2 = json.loads(enc.open(enc.wire, r2.content))
        assert d2["id"] == d1["id"]
        assert d2["client_id"] == "dict-m1"
        assert len(d2["segments"]) == 2
        assert "共 2 条" in d2["summary"]
        assert "18:22 · ChatGPT" in d2["transcript"]

        # 3rd consecutive text in WeChat -> merges into same card & lists both apps
        r3 = post_text(client, {
            "client_id": "dict-m3",
            "started_at": "2026-12-08T18:24:00+08:00",
            "ended_at": "2026-12-08T18:24:04+08:00",
            "text": "一会儿下楼拿个快递",
            "source_app": "微信",
        })
        assert r3.status_code == 200
        d3 = json.loads(enc.open(enc.wire, r3.content))
        assert d3["id"] == d1["id"]
        assert len(d3["segments"]) == 3
        assert "ChatGPT / 微信" in d3["scene"]

        # Re-posting an already-merged client_id is idempotent (still 3 segments!)
        r3_dup = post_text(client, {
            "client_id": "dict-m2",
            "started_at": "2026-12-08T18:22:30+08:00",
            "ended_at": "2026-12-08T18:22:36+08:00",
            "text": "以说我开个人版是用不到这个模型的，是吧？",
            "source_app": "ChatGPT",
        })
        assert r3_dup.status_code == 200
        d3_dup = json.loads(enc.open(enc.wire, r3_dup.content))
        assert d3_dup["id"] == d1["id"]
        assert len(d3_dup["segments"]) == 3

        # Sync staging twice (after merge update) updates in-place with zero duplicate blocks
        diary = Diary(settings.vault, settings.data_dir / "diary.lock")
        paths1, ok1 = diary.sync_staging(d1, None)
        assert ok1
        paths2, ok2 = diary.sync_staging(d3, None)
        assert ok2
        staging_content = Path(paths2[0]).read_text(encoding="utf-8")
        assert staging_content.count(f"<!-- vd:{d1['id']} -->") == 1
        assert "一会儿下楼拿个快递" in staging_content
        assert "共 3 条" in staging_content

        # Now insert an audio recording at 18:25 -> breaks the merge window!
        app.state.worker.store.add(
            b"\x00" * 64,
            {
                "client_id": "aud-break-1",
                "started_at": "2026-12-08T18:25:00+08:00",
                "ended_at": "2026-12-08T18:26:00+08:00",
                "started_utc": "2026-12-08T10:25:00Z",
                "local_date": "2026-12-08",
                "duration_ms": 60000,
                "mime_type": "audio/mp4",
                "status": "completed",
                "model": "qwen-audio-3.1-captioner",
            },
            None,
        )

        # Next voice-input text at 18:27 MUST start a brand new card (201, new id!)
        r4 = post_text(client, {
            "client_id": "dict-m4",
            "started_at": "2026-12-08T18:27:00+08:00",
            "ended_at": "2026-12-08T18:27:05+08:00",
            "text": "刚才那段语音录完了，继续打字",
            "source_app": "微信",
        })
        assert r4.status_code == 201
        d4 = json.loads(enc.open(enc.wire, r4.content))
        assert d4["id"] != d1["id"]
        assert len(d4["segments"]) == 1

        # Also verify WAF-friendly Base64 JSON envelope (X-VD-Body-Enc: aes-256-gcm-b64)
        from base64 import b64encode
        b64_cipher = b64encode(
            enc.seal(enc.wire, json.dumps({
                "client_id": "dict-m5",
                "started_at": "2026-12-08T18:28:00+08:00",
                "ended_at": "2026-12-08T18:28:03+08:00",
                "text": "用纯 ASCII JSON Base64 绕过 WAF 二进制误报",
                "source_app": "微信",
            }, ensure_ascii=False).encode("utf-8"))
        ).decode("ascii")
        r5 = client.post(
            "/api/v1/recordings/text",
            json={"enc": b64_cipher},
            headers={
                "Authorization": f"Bearer {settings.token}",
                "X-VD-Accept-Enc": ALGORITHM,
                "X-VD-Body-Enc": f"{ALGORITHM}-b64",
            },
        )
        assert r5.status_code == 200
        d5 = json.loads(enc.open(enc.wire, r5.content))
        assert d5["id"] == d4["id"]
        assert len(d5["segments"]) == 2
        assert "绕过 WAF" in d5["transcript"]


def test_failed_recordings_auto_requeue_every_30_minutes(tmp_path: Path):
    from datetime import datetime, timedelta
    from voice_diary.config import SHANGHAI

    settings = make_settings(tmp_path)
    enc = Encryption(settings.key)
    store = Store(settings.data_dir, enc)
    with store.serve():
        row, created = store.add(
            b"\x00" * 64,
            {
                "client_id": "aud-fail-retry-1",
                "started_at": "2026-12-08T22:00:00+08:00",
                "ended_at": "2026-12-08T22:30:00+08:00",
                "started_utc": "2026-12-08T14:00:00Z",
                "local_date": "2026-12-08",
                "duration_ms": 1800000,
                "mime_type": "audio/mp4",
                "status": "queued",
                "model": "qwen-audio-3.1-captioner",
            },
            None,
        )
        assert created
        claimed = store.claim_transcription()
        assert claimed is not None
        store.finish_transcription(claimed, "failed", error="DashScope captioner timed out")

        # 1) Just failed (<30 min ago) -> must NOT requeue yet
        assert store.requeue_due_failed(key_available=True, model=settings.model, interval_seconds=1800) == 0
        assert store.find(row["id"])["status"] == "failed"

        # 2) Backdate updated_at by 31 minutes -> MUST requeue!
        old_ts = (datetime.now(SHANGHAI) - timedelta(minutes=31)).isoformat(timespec="milliseconds")
        with store.transaction(write=True) as db:
            db.execute("UPDATE recordings SET updated_at=? WHERE id=?", (old_ts, row["id"]))
        assert store.requeue_due_failed(key_available=True, model=settings.model, interval_seconds=1800) == 1
        requeued = store.find(row["id"])
        assert requeued["status"] == "queued"
        assert requeued["error_message"] is None
        assert store.private_data(requeued)["auto_retry_count"] == 1

        # 3) Once max_auto_retries is reached, stops auto-requeuing
        claimed2 = store.claim_transcription()
        store.finish_transcription(claimed2, "failed", error="DashScope captioner timed out")
        with store.transaction(write=True) as db:
            db.execute("UPDATE recordings SET updated_at=? WHERE id=?", (old_ts, row["id"]))
        assert store.requeue_due_failed(
            key_available=True, model=settings.model, interval_seconds=1800, max_auto_retries=1
        ) == 0







def test_footprint_only_updates_stays_without_health_or_usage(settings, monkeypatch):
    from datetime import datetime
    from voice_diary.config import SHANGHAI
    from voice_diary import life

    monkeypatch.setattr(life, "fetch_weather", lambda *args, **kwargs: None)
    enc = Encryption(settings.key)
    headers = {"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM,
               "X-VD-Body-Enc": ALGORITHM, "Content-Type": "application/octet-stream"}
    today = datetime.now(SHANGHAI).date().isoformat()
    with TestClient(create_app(settings)) as client:
        store = Store(settings.data_dir, enc)
        store.save_health_snapshot({"date": today, "steps": 1234})
        original = store.get_health_snapshot(today)
        location = {"lat": 31.23, "lon": 121.47, "recorded_at": f"{today}T09:30:00+08:00"}
        response = client.post("/api/v1/life/telemetry", headers=headers,
                               content=enc.seal(enc.wire, json.dumps({"location": location}).encode()))
        assert response.status_code == 200
        overview = json.loads(enc.open(enc.wire, response.content))
        assert overview["current_location"]["recorded_at"] == location["recorded_at"]
        assert len(overview["stays"]) == 1 and overview["place_totals"]
        assert store.get_health_snapshot(today) == original
        assert store.latest_usage_snapshot(today) is None


def test_health_history_samples_sessions_and_agent_markdown(settings, monkeypatch):
    from datetime import datetime, timedelta
    from voice_diary.config import SHANGHAI
    from voice_diary import life

    monkeypatch.setattr(life, "fetch_weather", lambda *args, **kwargs: None)
    enc = Encryption(settings.key)
    headers = {
        "Authorization": f"Bearer {settings.token}",
        "X-VD-Accept-Enc": ALGORITHM,
        "X-VD-Body-Enc": ALGORITHM,
        "Content-Type": "application/octet-stream",
    }
    today_d = datetime.now(SHANGHAI).date()
    today = today_d.isoformat()
    yesterday = (today_d - timedelta(days=1)).isoformat()

    with TestClient(create_app(settings)) as client:
        store = Store(settings.data_dir, enc)
        store.save_health_snapshot({
            "date": yesterday,
            "steps": 2500,
            "heart_rate": {"latest_bpm": 80, "avg_bpm": 74, "min_bpm": 58, "max_bpm": 115, "resting_bpm": 62, "measured_at": f"{yesterday}T21:10:00+08:00"},
            "sleep": {"total_minutes": 420, "deep_minutes": 110, "light_minutes": 230, "rem_minutes": 80, "bedtime": f"{yesterday}T01:00:00+08:00", "wake_time": f"{yesterday}T08:00:00+08:00"},
        })

        payload = {
            "health": {
                "date": today,
                "steps": 1800,
                "from_health_connect": True,
                "heart_rate": {
                    "latest_bpm": 88,
                    "avg_bpm": 79,
                    "min_bpm": 67,
                    "max_bpm": 127,
                    "resting_bpm": 70,
                    "measured_at": f"{today}T20:27:00+08:00",
                    "samples": [
                        {"time": f"{today}T09:00:00+08:00", "bpm": 71},
                        {"time": f"{today}T14:30:00+08:00", "bpm": 127},
                        {"time": f"{today}T20:27:00+08:00", "bpm": 88},
                    ],
                },
                "sleep": {
                    "total_minutes": 486,
                    "deep_minutes": 133,
                    "light_minutes": 278,
                    "rem_minutes": 75,
                    "bedtime": f"{today}T03:26:00+08:00",
                    "wake_time": f"{today}T17:17:00+08:00",
                    "sessions": [
                        {"bedtime": f"{today}T03:26:00+08:00", "wake_time": f"{today}T05:03:00+08:00", "total_minutes": 97, "deep_minutes": 25, "light_minutes": 52, "rem_minutes": 20},
                        {"bedtime": f"{today}T10:30:00+08:00", "wake_time": f"{today}T17:17:00+08:00", "total_minutes": 389, "deep_minutes": 108, "light_minutes": 226, "rem_minutes": 55},
                    ],
                },
            }
        }
        resp = client.post("/api/v1/life/telemetry", headers=headers, content=enc.seal(enc.wire, json.dumps(payload).encode()))
        assert resp.status_code == 200
        overview = json.loads(enc.open(enc.wire, resp.content))
        assert len(overview["health_history"]) == 2
        assert overview["health_history"][0]["date"] == today
        assert len(overview["health"]["heart_rate"]["samples"]) == 3
        assert len(overview["health"]["sleep"]["sessions"]) == 2

        h_resp = client.get("/api/v1/life/health/history?days=30", headers={"Authorization": f"Bearer {settings.token}", "X-VD-Accept-Enc": ALGORITHM})
        assert h_resp.status_code == 200
        h_doc = json.loads(enc.open(enc.wire, h_resp.content))
        assert len(h_doc["items"]) == 2

        board = (settings.vault / "Halna" / "生活记录" / "待办与状态.md").read_text(encoding="utf-8")
        assert "## 近期心率与睡眠表（最近 14 天）" in board
        assert f"| {today} |" in board
        assert f"| {yesterday} |" in board
        assert "睡眠分段：" in board

        hist_md = (settings.vault / "Halna" / "生活记录" / "健康与睡眠历史.md").read_text(encoding="utf-8")
        assert "## 每日心率与睡眠总表（最近 30 天）" in hist_md
        assert "## 今日心率时间明细" in hist_md
        assert "| 14:30 | 127 |" in hist_md
        assert "## 睡眠分段明细" in hist_md
