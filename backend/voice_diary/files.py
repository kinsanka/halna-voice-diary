import os
from pathlib import Path
from tempfile import NamedTemporaryFile


def private_dir(path: Path) -> None:
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    try:
        path.chmod(0o700)
    except (PermissionError, OSError):
        # Network filesystems (SMB/CIFS/NFS NAS mounts) may not support POSIX chmod
        pass


def sync_directory(path: Path) -> None:
    fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY)
    try:
        try:
            os.fsync(fd)
        except OSError:
            pass
    finally:
        os.close(fd)


def atomic_write(path: Path, data: bytes, mode: int = 0o600) -> None:
    temp_path = None
    try:
        with NamedTemporaryFile(prefix=".vd-", suffix=".tmp", dir=path.parent, delete=False) as file:
            temp_path = Path(file.name)
            file.write(data)
            file.flush()
            try:
                os.fchmod(file.fileno(), mode)
            except (PermissionError, OSError):
                pass
            try:
                os.fsync(file.fileno())
            except OSError:
                pass
        os.replace(temp_path, path)
        sync_directory(path.parent)
    finally:
        if temp_path is not None:
            temp_path.unlink(missing_ok=True)
