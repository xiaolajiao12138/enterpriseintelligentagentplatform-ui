#!/usr/bin/env python3
"""在隔离Qdrant容器恢复本任务备份，并逐点比较向量与payload摘要。"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[2]


def request(base, path, body=None):
    """只请求本地验证端口，点正文仅参与内存摘要，不写日志。"""
    data = None if body is None else json.dumps(body).encode()
    call = urllib.request.Request(base + path, data=data, headers={'Content-Type': 'application/json'})
    with urllib.request.urlopen(call, timeout=30) as response:
        return json.load(response)['result']


def points(base, collection):
    """按点ID归一化全部向量与payload，检查备份恢复的实际内容。"""
    records, offset = [], None
    while True:
        query = {'limit': 256, 'with_payload': True, 'with_vector': True}
        if offset is not None:
            query['offset'] = offset
        page = request(base, '/collections/' + collection + '/points/scroll', query)
        records.extend(page['points'])
        offset = page.get('next_page_offset')
        if offset is None:
            break
    records.sort(key=lambda value: str(value['id']))
    encoded = json.dumps(records, ensure_ascii=False, sort_keys=True, separators=(',', ':')).encode()
    return {'points': len(records), 'sha256': hashlib.sha256(encoded).hexdigest()}


def main():
    """只创建并停止本次独占容器，不操作原Qdrant服务或原集合。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--manifest', required=True)
    args = parser.parse_args()
    path = Path(args.manifest).resolve()
    if not path.is_relative_to(ROOT / 'backups' / 'relational'):
        raise ValueError('必须使用本次关系迁移的宿主机备份')
    manifest = json.loads(path.read_text())
    snapshot = path.parent / manifest['qdrant']['snapshot']
    os.umask(0o077)
    suffix = str(int(time.time()))
    output = ROOT / 'runtime' / 'relational' / ('qdrant-restore-' + suffix)
    output.mkdir(parents=True)
    config = output / 'config.yaml'
    config.write_text('storage:\n  storage_path: /qdrant/storage\n  snapshots_path: /qdrant/snapshots\n'
        'service:\n  host: 0.0.0.0\n  http_port: 6333\n  grpc_port: 6334\ntelemetry_disabled: true\n')
    container = 'newplatform-relational-qdrant-' + suffix
    port = 16343
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', port))
    command = ['docker', 'run', '--detach', '--name', container,
        '--publish', '127.0.0.1:' + str(port) + ':6333',
        '--mount', 'type=bind,src=' + str(ROOT / '.cache/qdrant-bin') + ',dst=/opt/qdrant,readonly',
        '--mount', 'type=bind,src=' + str(output) + ',dst=/qdrant',
        '--mount', 'type=bind,src=' + str(snapshot) + ',dst=/backup/full.snapshot,readonly',
        'ubuntu:24.04', '/opt/qdrant/qdrant', '--config-path', '/qdrant/config.yaml',
        '--storage-snapshot', '/backup/full.snapshot', '--disable-telemetry']
    launch = subprocess.run(command, text=True, capture_output=True, timeout=30)
    if launch.returncode:
        raise RuntimeError('隔离向量恢复容器启动失败；原服务未改变')
    report = {'command': command, 'cwd': str(ROOT), 'container': container, 'snapshot': str(snapshot),
              'checks': [], 'passed': False}
    restored = 'http://127.0.0.1:' + str(port)
    try:
        for _ in range(180):
            try:
                target_names = sorted(x['name'] for x in request(restored, '/collections')['collections'])
                break
            except Exception:
                time.sleep(1)
        else:
            raise RuntimeError('隔离向量恢复实例未就绪')
        source = 'http://127.0.0.1:16333'
        source_names = sorted(x['name'] for x in request(source, '/collections')['collections'])
        if source_names != target_names:
            raise RuntimeError('恢复后集合清单不一致')
        for name in source_names:
            original, recovered = points(source, name), points(restored, name)
            report['checks'].append({'collection': name, 'source': original, 'restored': recovered,
                                      'matches': original == recovered})
        report['passed'] = all(row['matches'] for row in report['checks'])
        if not report['passed']:
            raise RuntimeError('备份时点至核验间点内容不同，必须查看差异并重新停写备份')
    finally:
        log = subprocess.run(['docker', 'logs', container], capture_output=True, text=True, timeout=15)
        (output / 'restore.log').write_text(log.stdout + log.stderr)
        stopped = subprocess.run(['docker', 'stop', container], capture_output=True, text=True, timeout=30)
        report['stopExit'] = stopped.returncode
        target = ROOT / 'evidence' / 'relational' / ('vector-restore-' + suffix + '.json')
        target.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'marker': 'RELATIONAL_VECTOR_RESTORE_OK', 'collections': len(report['checks']),
                      'points': sum(x['source']['points'] for x in report['checks']), 'report': str(target)}))


if __name__ == '__main__':
    main()
