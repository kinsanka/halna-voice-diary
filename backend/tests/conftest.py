import io
import math
import struct
import wave

import pytest

from voice_diary.config import Settings


@pytest.fixture
def wav_audio():
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as audio:
        audio.setnchannels(2)
        audio.setsampwidth(2)
        audio.setframerate(8000)
        for index in range(240):
            sample = int(math.sin(index * 0.4) * 2500)
            audio.writeframesraw(struct.pack("<hh", sample, sample))
    return buffer.getvalue()


@pytest.fixture
def settings(tmp_path, monkeypatch):
    monkeypatch.delenv("DASHSCOPE_API_KEY", raising=False)
    vault = tmp_path / "vault"
    templates = vault / "模板"
    templates.mkdir(parents=True)
    (templates / "日记模板.md").write_text(
        "---\ndate: '{{date:YYYY-MM-DD dddd}} {{time:HH:mm}}'\n---\n"
        "# {{date:YYYY-MM-DD dddd}}\n"
        "## 🕰️ 时间轴记录\n```contributionGraph\n"
        "title: example\n## 🎙️ 语音时间轴\n```\n",
        encoding="utf-8",
    )
    return Settings(
        token="pytest-token-owner-only", key=bytes(range(32)), data_dir=tmp_path / "data",
        vault=vault, env_file=tmp_path / "diary.env", hermes_env=tmp_path / "hermes.env",
    )
