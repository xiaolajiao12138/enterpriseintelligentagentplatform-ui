"""平台固定文件读取器：只输出已打开普通文件的有界字节，不执行传入代码。"""
import os
from pathlib import PurePosixPath
import stat
import sys


def main():
    base, relative = PurePosixPath(sys.argv[1]), PurePosixPath(sys.argv[2])
    limit = int(sys.argv[3])
    if not base.is_absolute() or relative.is_absolute() or not relative.parts or ".." in relative.parts or limit < 0:
        return 2
    directory = None
    source = None
    try:
        # 从根目录逐级打开 base，O_NOFOLLOW 不能只施加在完整路径的最后一级。
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        directory = os.open(base.anchor, flags)
        for part in (*base.parts[1:], *relative.parts[:-1]):
            child = os.open(part, flags, dir_fd=directory)
            os.close(directory)
            directory = child
        source = os.open(relative.parts[-1], os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
        metadata = os.fstat(source)
        if not stat.S_ISREG(metadata.st_mode):
            return 2
        if metadata.st_size > limit:
            return 3
        remaining = limit + 1
        while remaining:
            chunk = os.read(source, min(65536, remaining))
            if not chunk:
                return 0
            remaining -= len(chunk)
            if remaining == 0:
                return 3
            sys.stdout.buffer.write(chunk)
        return 3
    except (OSError, ValueError):
        return 2
    finally:
        if source is not None:
            os.close(source)
        if directory is not None:
            os.close(directory)


if __name__ == "__main__":
    sys.exit(main())
