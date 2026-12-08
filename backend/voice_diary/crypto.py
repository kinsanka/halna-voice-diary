import json
import os

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

ALGORITHM = "aes-256-gcm"
NONCE_BYTES = 12
OVERHEAD = NONCE_BYTES + 16
NOTE_AAD = b"vd-upload-note\x00"


def json_bytes(value: object) -> bytes:
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()


class Encryption:
    def __init__(self, key: bytes):
        storage_key = HKDF(
            algorithm=hashes.SHA256(), length=32, salt=None, info=b"halna-voice-diary/storage/v1"
        ).derive(key)
        self.wire = AESGCM(key)
        self.storage = AESGCM(storage_key)

    @staticmethod
    def seal(cipher: AESGCM, plaintext: bytes, aad: bytes = b"") -> bytes:
        nonce = os.urandom(NONCE_BYTES)
        return nonce + cipher.encrypt(nonce, plaintext, aad)

    @staticmethod
    def open(cipher: AESGCM, envelope: bytes, aad: bytes = b"") -> bytes:
        return cipher.decrypt(envelope[:NONCE_BYTES], envelope[NONCE_BYTES:], aad)

    def seal_storage(self, purpose: str, recording_id: str, plaintext: bytes) -> bytes:
        return self.seal(self.storage, plaintext, f"{purpose}:{recording_id}".encode())

    def open_storage(self, purpose: str, recording_id: str, envelope: bytes) -> bytes:
        return self.open(self.storage, envelope, f"{purpose}:{recording_id}".encode())
