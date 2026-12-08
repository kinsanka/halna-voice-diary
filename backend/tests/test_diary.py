from concurrent.futures import ThreadPoolExecutor

from voice_diary.diary import Diary, TIMELINE


def recording(recording_id):
    return {
        "id": recording_id, "started_at": "2026-12-06T18:52:00-05:00",
        "ended_at": "2026-12-06T18:53:00-05:00", "summary": "美好的一天",
        "mood": "平静", "scene": "室外", "speakers": ["说话人1"],
        "transcript": "回来时下雨了。\n```\n## 无关标题\n<!-- vd:rec_other -->",
        "segments": [],
    }


def test_sync_creates_weekday_renders_template_and_is_idempotent(settings, tmp_path):
    diary = Diary(settings.vault, tmp_path / "diary.lock")
    item = recording("rec_1")
    paths, synced = diary.sync(item, "我的备注")
    assert synced
    assert len(paths) == 2
    daily = settings.vault / "日志/2026/12/2026-12-07.md"
    halna = settings.vault / "Halna/生活记录/日常记录/2026-12-07.md"
    assert paths == [str(daily), str(halna)]
    first = daily.read_text()
    second = halna.read_text()
    assert "2026-12-07 星期一 07:52" in first
    assert f"```contributionGraph\ntitle: example\n{TIMELINE}\n```\n\n{TIMELINE}" in first
    assert "### 07:52 - 07:53 · 美好的一天" in first
    assert "备注：我的备注" in first
    assert "\\#\\# 无关标题" in first
    assert "<!-- vd:rec_other -->" not in first
    assert second.startswith("# 2026-12-07\n\n- [语音日记 07:52] （室外/平静）美好的一天")
    for _ in range(2):
        assert diary.sync(item, None) == (paths, True)
    assert daily.read_text() == first
    assert halna.read_text() == second


def test_sync_concurrent_entries_preserves_sections_and_repairs_partial_sync(settings, tmp_path):
    diary = Diary(settings.vault, tmp_path / "diary.lock")
    daily = settings.vault / "日志/2026/12/2026-12-07.md"
    daily.parent.mkdir(parents=True)
    graph = "````contributionGraph\n```\n# inside\n````\n"
    daily.write_text(f"# Notes\n{graph}\n{TIMELINE}\n\nExisting entry\n\n## Next section\nKeep me\n")
    halna = settings.vault / "Halna/生活记录/日常记录/2026-12-07.md"
    halna.mkdir(parents=True)
    paths, synced = diary.sync(recording("rec_1"), None)
    assert not synced
    assert paths == [str(daily)]
    halna.rmdir()

    jobs = [recording("rec_1"), recording("rec_2"), recording("rec_2"), recording("rec_3")]
    with ThreadPoolExecutor(max_workers=4) as pool:
        results = list(pool.map(lambda item: diary.sync(item, None), jobs))
    assert all(sync for _, sync in results)
    document = daily.read_text()
    assert document.startswith(f"# Notes\n{graph}\n{TIMELINE}\n\nExisting entry\n\n")
    assert document.endswith("## Next section\nKeep me\n")
    snippets = halna.read_text()
    for item in ("rec_1", "rec_2", "rec_3"):
        marker = f"<!-- vd:{item} -->"
        assert document.count(marker) == 1
        assert snippets.count(marker) == 1
    assert "## Next section\nKeep me\n" in document


def test_incomplete_graph_is_preserved(settings, tmp_path):
    diary = Diary(settings.vault, tmp_path / "diary.lock")
    daily = settings.vault / "日志/2026/12/2026-12-07.md"
    daily.parent.mkdir(parents=True)
    original = "# Diary\n```contributionGraph\nexisting"
    daily.write_text(original)
    paths, synced = diary.sync(recording("rec_1"), None)
    assert not synced
    assert len(paths) == 1
    assert daily.read_text() == original
