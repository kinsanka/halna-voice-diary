import os
import secrets
from base64 import b64decode, b64encode
from dataclasses import dataclass, field
from pathlib import Path
from zoneinfo import ZoneInfo

from dotenv import dotenv_values

BACKEND_DIR = Path(__file__).resolve().parents[1]
DEFAULT_ENV = Path.home() / ".config/halna-voice-diary.env"
DEFAULT_HERMES_ENV = Path.home() / ".hermes/.env"
SHANGHAI = ZoneInfo("Asia/Shanghai")
DEFAULT_DASHSCOPE_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1"


def read_env(path: Path) -> dict:
    return dotenv_values(path, interpolate=False) if path.is_file() else {}


def create_credentials(path: Path = DEFAULT_ENV) -> bool:
    """Create a private settings file once; existing contents are preserved."""
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    except FileExistsError:
        if path.is_symlink() or not path.is_file():
            raise ValueError("The credentials path must be a regular file")
        path.chmod(0o600)
        return False
    with os.fdopen(fd, "w", encoding="ascii") as file:
        file.write(
            f"VOICE_DIARY_TOKEN={secrets.token_hex(32)}\n"
            f"VOICE_DIARY_ENC_KEY={b64encode(secrets.token_bytes(32)).decode('ascii')}\n"
            "VOICE_DIARY_REQUIRE_ENC=true\n"
        )
        file.flush()
        os.fsync(file.fileno())
    return True


@dataclass(frozen=True)
class Settings:
    token: str = field(repr=False)
    key: bytes = field(repr=False)
    data_dir: Path
    vault: Path
    env_file: Path
    hermes_env: Path
    require_encryption: bool = True
    host: str = "0.0.0.0"
    port: int = 8765
    model: str = "qwen-audio-3.1-captioner"
    dashscope_url: str = DEFAULT_DASHSCOPE_URL
    raw_to_daily: bool = True
    audio_dir: Path | None = None

    @classmethod
    def load(cls, env_file: Path = DEFAULT_ENV) -> "Settings":
        values = read_env(env_file)
        hermes_values = read_env(DEFAULT_HERMES_ENV)

        def get(name: str, default: str = "") -> str:
            return os.environ.get(name, values.get(name) or hermes_values.get(name) or default)

        token = get("VOICE_DIARY_TOKEN")
        if not token or not token.isascii() or any(char.isspace() for char in token):
            raise ValueError("VOICE_DIARY_TOKEN must be a nonempty ASCII bearer token")
        encoded = get("VOICE_DIARY_ENC_KEY")
        try:
            key = b64decode(encoded, validate=True)
        except ValueError:
            raise ValueError("VOICE_DIARY_ENC_KEY must be padded standard Base64") from None
        if len(key) != 32 or b64encode(key).decode("ascii") != encoded:
            raise ValueError("VOICE_DIARY_ENC_KEY must encode 32 bytes as padded standard Base64")
        require = get("VOICE_DIARY_REQUIRE_ENC", "true").lower()
        if require not in {"true", "false"}:
            raise ValueError("VOICE_DIARY_REQUIRE_ENC must be true or false")
        raw_to_daily = get("VOICE_DIARY_RAW_TO_DAILY", "true").lower()
        if raw_to_daily not in {"true", "false"}:
            raise ValueError("VOICE_DIARY_RAW_TO_DAILY must be true or false")
        audio_dir_raw = get("VOICE_DIARY_AUDIO_DIR", "").strip()
        return cls(
            token=token,
            key=key,
            data_dir=BACKEND_DIR / "data",
            vault=Path(get("OBSIDIAN_VAULT_PATH", str(Path.home() / "Obsidian Vault"))),
            env_file=env_file,
            hermes_env=DEFAULT_HERMES_ENV,
            require_encryption=require == "true",
            host=get("VOICE_DIARY_HOST", "0.0.0.0"),
            port=int(get("VOICE_DIARY_PORT", "8765")),
            model=get("QWEN_CAPTIONER_MODEL", "qwen-audio-3.1-captioner"),
            dashscope_url=get("DASHSCOPE_BASE_URL", DEFAULT_DASHSCOPE_URL).rstrip("/"),
            raw_to_daily=raw_to_daily == "true",
            audio_dir=Path(audio_dir_raw).expanduser() if audio_dir_raw else None,
        )

    def captioner_key(self) -> str | None:
        key = os.environ.get("DASHSCOPE_API_KEY", "").strip()
        if key:
            return key
        for path in (self.env_file, self.hermes_env):
            key = (read_env(path).get("DASHSCOPE_API_KEY") or "").strip()
            if key:
                return key
        return None
