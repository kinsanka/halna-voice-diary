import subprocess

import pytest

from voice_diary.captioner import (
    CaptionError,
    merge_caption_chunks,
    normalize_audio,
    parse_completion,
    parse_extracted_tasks,
    split_mp3_chunks,
)


def answer(content):
    return {"choices": [{"message": {"content": content}}]}


def test_plain_caption_content_blocks_and_missing_response():
    result = parse_completion(answer([{"type": "text", "text": "第一句"}, {"type": "text", "text": "第二句"}]))
    assert result["transcript"] == "第一句\n第二句"
    assert result["usage"] == {"prompt_tokens": 0, "completion_tokens": 0}
    with pytest.raises(CaptionError, match="no caption"):
        parse_completion({"choices": []})


def test_structured_caption_skips_invalid_segments():
    result = parse_completion(answer(
        '{"transcript":"hello","speakers":["speaker",7],'
        '"segments":[{"start_sec":-1,"end_sec":2,"text":"bad"},'
        '{"start_sec":1,"end_sec":0,"text":"backwards"},'
        '{"start_sec":0,"end_sec":1,"speaker":"speaker","text":"hello"}]}'
    ))
    assert result["speakers"] == ["speaker"]
    assert result["segments"] == [{"start_sec": 0.0, "end_sec": 1.0, "speaker": "speaker", "text": "hello"}]


def test_normalize_nonstreamable_m4a_and_clean_up(tmp_path, wav_audio):
    from_m4a = tmp_path / "source.m4a"
    subprocess.run(
        ["ffmpeg", "-v", "error", "-f", "wav", "-i", "pipe:0", "-c:a", "aac", str(from_m4a)],
        input=wav_audio, check=True,
    )
    converted = normalize_audio(from_m4a.read_bytes(), "audio/mp4", tmp_path)
    probe = subprocess.run(
        [
            "ffprobe", "-v", "error", "-show_entries", "stream=sample_rate,channels",
            "-of", "default=nw=1", "-i", "pipe:0",
        ],
        input=converted, capture_output=True, check=True,
    )
    assert b"sample_rate=16000" in probe.stdout
    assert b"channels=1" in probe.stdout
    with pytest.raises(CaptionError, match="conversion failed"):
        normalize_audio(b"not audio", "audio/mp4", tmp_path)
    assert set(tmp_path.iterdir()) == {from_m4a}


def test_split_mp3_chunks_and_merge_offsets(tmp_path):
    long_mp3 = tmp_path / "long.mp3"
    subprocess.run(
        [
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=7",
            "-ac", "1", "-ar", "16000", "-b:a", "48k", str(long_mp3),
        ],
        check=True,
    )
    chunks = split_mp3_chunks(long_mp3.read_bytes(), tmp_path, max_chunk_sec=3)
    assert len(chunks) == 3
    assert [offset for offset, _ in chunks] == [0.0, 3.0, 6.0]
    assert all(len(data) > 256 for _, data in chunks)
    # No leftover plaintext files in work_dir
    assert set(tmp_path.iterdir()) == {long_mp3}

    merged = merge_caption_chunks([
        (0.0, {
            "transcript": "第一段话", "summary": "开头", "mood": "平静", "scene": "室内",
            "speakers": ["说话人1"],
            "segments": [{"start_sec": 0.5, "end_sec": 2.0, "speaker": "说话人1", "text": "第一段话"}],
            "usage": {"prompt_tokens": 10, "completion_tokens": 20},
        }),
        (270.0, {
            "transcript": "第二段话", "summary": "继续", "mood": "平静 / 专注", "scene": "室内 · 敲键盘",
            "speakers": ["说话人1", "说话人2"],
            "segments": [{"start_sec": 1.2, "end_sec": 4.5, "speaker": "说话人2", "text": "第二段话"}],
            "usage": {"prompt_tokens": 15, "completion_tokens": 25},
        }),
    ])
    assert merged["transcript"] == "第一段话\n第二段话"
    assert merged["speakers"] == ["说话人1", "说话人2"]
    assert merged["mood"] == "平静 / 专注"
    assert merged["scene"] == "室内 · 敲键盘"
    assert merged["segments"] == [
        {"start_sec": 0.5, "end_sec": 2.0, "speaker": "说话人1", "text": "第一段话"},
        {"start_sec": 271.2, "end_sec": 274.5, "speaker": "说话人2", "text": "第二段话"},
    ]
    assert merged["usage"] == {"prompt_tokens": 25, "completion_tokens": 45}


def test_parse_extracted_tasks_media_flag():
    parsed = parse_extracted_tasks(
        '{"summary":"刷短视频/媒体外放","has_media_playback":true,"todos":[],"completed":[],"signals":[]}'
    )
    assert parsed["summary"] == "刷短视频/媒体外放"
    assert parsed["has_media_playback"] is True
    assert parsed["todos"] == []


def test_resilient_chunk_splits_on_timeout(tmp_path, monkeypatch):
    from voice_diary.captioner import Captioner

    long_mp3 = tmp_path / "long_timeout.mp3"
    subprocess.run(
        [
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=440:duration=120",
            "-ac", "1", "-ar", "16000", "-b:a", "48k", str(long_mp3),
        ],
        check=True,
    )
    mp3_bytes = long_mp3.read_bytes()
    cap = Captioner("https://dashscope.aliyuncs.com/compatible-mode/v1")
    calls: list[int] = []

    def fake_single(piece: bytes, model: str, key: str) -> dict:
        calls.append(len(piece))
        # Simulate timeout on full 120s chunk, succeed on <=65s split sub-chunks
        if len(piece) > 500_000:
            raise CaptionError("DashScope captioner timed out (status=RUNNING after 300s)")
        return {
            "transcript": f"sub_{len(calls)}",
            "summary": "分段成功",
            "mood": "平静",
            "scene": "室内",
            "speakers": ["说话人1"],
            "segments": [{"start_sec": 1.0, "end_sec": 3.0, "speaker": "说话人1", "text": f"sub_{len(calls)}"}],
            "usage": {"prompt_tokens": 5, "completion_tokens": 10},
        }

    monkeypatch.setattr(cap, "_run_single_captioner_chunk", fake_single)
    offset, merged = cap._transcribe_captioner_chunk_resilient(0.0, mp3_bytes, tmp_path, "qwen-audio-3.1-captioner", "k")
    assert offset == 0.0
    assert len(calls) == 3  # 1 failed full chunk + 2 succeeded 60s sub-chunks
    assert merged["transcript"] == "sub_2\nsub_3"
    assert [seg["start_sec"] for seg in merged["segments"]] == [1.0, 62.0]
    assert merged["usage"] == {"prompt_tokens": 10, "completion_tokens": 20}
