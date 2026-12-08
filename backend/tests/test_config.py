import base64
import stat

import pytest

from voice_diary.config import Settings, create_credentials


def test_create_private_credentials_once(tmp_path, monkeypatch):
    for name in ("VOICE_DIARY_TOKEN", "VOICE_DIARY_ENC_KEY", "VOICE_DIARY_REQUIRE_ENC"):
        monkeypatch.delenv(name, raising=False)
    location = tmp_path / "config" / "diary.env"
    assert create_credentials(location)
    original = location.read_bytes()
    assert not create_credentials(location)
    assert location.read_bytes() == original
    assert stat.S_IMODE(location.stat().st_mode) == 0o600
    settings = Settings.load(location)
    assert len(settings.token) == 64
    assert len(settings.key) == 32
    assert settings.require_encryption


def test_reject_noncanonical_key(settings, monkeypatch):
    monkeypatch.setenv("VOICE_DIARY_TOKEN", settings.token)
    encoded = base64.b64encode(settings.key).decode("ascii")
    monkeypatch.setenv("VOICE_DIARY_ENC_KEY", encoded.rstrip("="))
    with pytest.raises(ValueError, match="padded standard Base64"):
        Settings.load(settings.env_file)


def test_dynamic_captioner_key_priority(settings, monkeypatch):
    assert settings.captioner_key() is None
    settings.hermes_env.write_text("DASHSCOPE_API_KEY=hermes\n")
    assert settings.captioner_key() == "hermes"
    settings.env_file.write_text("DASHSCOPE_API_KEY=diary\n")
    assert settings.captioner_key() == "diary"
    monkeypatch.setenv("DASHSCOPE_API_KEY", "process")
    assert settings.captioner_key() == "process"
    monkeypatch.delenv("DASHSCOPE_API_KEY")
    settings.env_file.write_text("DASHSCOPE_API_KEY=diary-new\n")
    assert settings.captioner_key() == "diary-new"
