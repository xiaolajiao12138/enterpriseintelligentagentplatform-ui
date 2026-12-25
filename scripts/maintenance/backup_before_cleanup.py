#!/usr/bin/env python3
"""备份本平台当前关系schema、业务文件和向量快照，供精确测试数据清理恢复使用。"""
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]


def digest(path):
    """流式校验备份文件，仅记录摘要，不输出正文。"""
    checksum = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            checksum.update(block)
    return checksum.hexdigest()


def main():
    """只读取授权的newplatform schema，不备份或更改其他业务模式。"""
    os.umask(0o077)
    stamp = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d_%H%M%S')
    target = ROOT / 'backups' / 'test-data-cleanup' / stamp
    target.mkdir(parents=True, mode=0o700)
    report = {'status': 'RUNNING', 'directory': str(target), 'schema': 'newplatform'}
    with (target / 'newplatform.dump').open('wb') as output:
        command = ['docker', 'exec', 'newplatform-pg924', 'pg_dump', '-U', 'postgres', '-n', 'newplatform', '-Fc', '--no-owner', 'postgres']
        result = subprocess.run(command, stdout=output, stderr=subprocess.PIPE, timeout=120)
        assert result.returncode == 0, '关系schema备份失败'
    with (target / 'newplatform.dump').open('rb') as source:
        result = subprocess.run(['docker', 'exec', '-i', 'newplatform-pg924', 'pg_restore', '-l'], stdin=source, capture_output=True, timeout=30)
        assert result.returncode == 0 and b'auth_bundle_menu' in result.stdout, '备份目录无法校验'
    sources = [ROOT / 'runtime' / name for name in ['files', 'scripts', 'skills', 'storage-seaweed']]
    files = {str(file.relative_to(ROOT / 'runtime')): digest(file) for source in sources if source.exists() for file in source.rglob('*') if file.is_file()}
    with tarfile.open(target / 'runtime-business-files.tar.gz', 'w:gz') as archive:
        for source in sources:
            if source.exists():
                archive.add(source, arcname=source.name)
    with tarfile.open(target / 'runtime-business-files.tar.gz') as archive:
        actual = {member.name: hashlib.sha256(archive.extractfile(member).read()).hexdigest() for member in archive.getmembers() if member.isfile()}
        assert files == actual, '业务文件备份摘要不一致'
    request = urllib.request.Request('http://127.0.0.1:16333/snapshots', data=b'', method='POST')
    with urllib.request.urlopen(request, timeout=120) as response:
        snapshot = json.load(response)['result']['name']
    assert '/' not in snapshot and '..' not in snapshot
    with urllib.request.urlopen('http://127.0.0.1:16333/snapshots/' + snapshot, timeout=60) as source, (target / snapshot).open('wb') as output:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            output.write(block)
    with tarfile.open(target / snapshot) as archive:
        assert archive.getmembers(), '向量快照为空'
    report.update(status='PASS', databaseArchiveReadable=True, businessFileHashesMatch=True,
                  businessFiles=len(files), hashes={file.name: digest(file) for file in target.iterdir() if file.is_file()},
                  restoreLimit='已校验归档可读及业务文件摘要，未向生产schema执行回退恢复')
    (target / 'manifest.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    evidence = ROOT / 'evidence' / 'usable-resources'
    evidence.mkdir(parents=True, exist_ok=True)
    (evidence / 'backup.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'marker': 'REAL_RESOURCE_BACKUP_PASSED', 'directory': str(target), 'businessFiles': len(files)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
