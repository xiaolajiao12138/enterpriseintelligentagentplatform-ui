#!/usr/bin/env python3
"""为本平台关系模型迁移生成宿主机受限备份，并恢复到独立数据库核验。"""
import argparse
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
CONTAINER = 'agentcode-postgres92'


def sha(path):
    """流式计算备份摘要，不把文件内容输出到日志。"""
    digest = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()


def psql(database, sql):
    """只连接本任务容器，通过标准输入提交受控 SQL。"""
    result = subprocess.run(['docker', 'exec', '-i', CONTAINER, 'psql', '-X', '-qAt', '-v',
        'ON_ERROR_STOP=1', '-U', 'postgres', '-d', database], input=sql, text=True,
        capture_output=True, timeout=90)
    if result.returncode:
        raise RuntimeError('备份数据库核验失败，未输出 SQL 数据或凭证')
    return result.stdout.strip()


def fingerprint(database):
    """按旧复合主键排序比较整行摘要，包含正文、时间、版本及删除墓碑。"""
    rows = psql(database, "SELECT kind,id,version,status_cd,md5(payload),COALESCE(owner_id,''),"
        "COALESCE(resource_id,''),created_at,updated_at FROM newplatform.platform_record ORDER BY kind,id;")
    counts = psql(database, "SELECT kind,count(*),sum(CASE WHEN status_cd='DELETED' THEN 1 ELSE 0 END) "
        "FROM newplatform.platform_record GROUP BY kind ORDER BY kind;")
    return {'sha256': hashlib.sha256(rows.encode()).hexdigest(),
        'counts': [{'kind': k, 'total': int(n), 'deleted': int(d)}
                   for k, n, d in (line.split('|') for line in counts.splitlines())]}


def archive_files(destination, names):
    """归档本平台文件后恢复逐字节核验；配置备份只保存在0700目录。"""
    paths = []
    for name in names:
        base = ROOT / 'runtime' / name
        if base.exists():
            paths.extend(p for p in base.rglob('*') if p.is_file())
    expected = {str(p.relative_to(ROOT / 'runtime')): sha(p) for p in paths}
    archive = destination / 'runtime.tar.gz'
    with tarfile.open(archive, 'w:gz') as output:
        for name in names:
            path = ROOT / 'runtime' / name
            if path.exists():
                output.add(path, arcname=name)
    restored = destination / 'restored-runtime'
    restored.mkdir(mode=0o700)
    with tarfile.open(archive) as source:
        for member in source.getmembers():
            if member.issym() or member.islnk() or not (restored / member.name).resolve().is_relative_to(restored):
                raise RuntimeError('备份包含不能安全恢复的链接或路径')
        source.extractall(restored)
    actual = {str(p.relative_to(restored)): sha(p) for p in restored.rglob('*') if p.is_file()}
    if actual != expected:
        raise RuntimeError('文件备份恢复摘要不一致，不能用于切换')
    (destination / 'runtime-manifest.private.json').write_text(json.dumps(expected, ensure_ascii=False, indent=2))
    return {'files': len(expected), 'archiveBytes': archive.stat().st_size,
            'sha256': sha(archive), 'restoredHashesMatch': True}


def vector_snapshot(destination, existing=None):
    """保留旧隔离Qdrant 16333快照工具；与主应用云端Qdrant配置无关。"""
    base = 'http://127.0.0.1:16333'
    with urllib.request.urlopen(base + '/collections', timeout=30) as response:
        collections = json.load(response)['result']['collections']
    if existing:
        with urllib.request.urlopen(base + '/snapshots', timeout=30) as response:
            item = next(x for x in json.load(response)['result'] if x['name'] == existing)
    else:
        # 完整快照包含各集合WAL，生成时间可能超过一分钟；调用进程由工具异步跟踪。
        request = urllib.request.Request(base + '/snapshots', data=b'', method='POST')
        with urllib.request.urlopen(request, timeout=180) as response:
            item = json.load(response)['result']
    name = item['name']
    if '/' in name or '..' in name:
        raise RuntimeError('Qdrant 快照路径无效')
    target = destination / name
    with urllib.request.urlopen(base + '/snapshots/' + name, timeout=60) as source, target.open('wb') as output:
        while block := source.read(1024 * 1024):
            output.write(block)
    if item.get('size') != target.stat().st_size:
        raise RuntimeError('Qdrant 快照长度不匹配')
    with tarfile.open(target) as archive:
        members = archive.getmembers()
        if not members:
            raise RuntimeError('Qdrant 快照为空')
    return {'collections': len(collections), 'snapshot': name, 'bytes': target.stat().st_size,
            'sha256': sha(target), 'archiveReadable': True,
            'restoration': '快照下载及归档可读已核验；向量服务恢复另在隔离容器验证'}


def main():
    """创建独立恢复库并对账；源数据库和旧业务实例保持不变。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--label', choices=['baseline', 'final'], default='baseline')
    parser.add_argument('--existing-snapshot', help='仅基线备份可接续服务端已生成的原生快照')
    args = parser.parse_args()
    if args.label == 'final' and args.existing_snapshot:
        raise RuntimeError('最终备份必须生成停写后的新快照')
    os.umask(0o077)
    stamp = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%d_%H%M%S')
    directory = ROOT / 'backups' / 'relational' / (stamp + '_' + args.label)
    directory.mkdir(parents=True, mode=0o700)
    database = 'newplatform_restore_' + stamp
    version_num = int(psql('agent_platform', 'SHOW server_version_num;'))
    if version_num not in (90204, 90223):
        raise RuntimeError('迁移备份只接受 PostgreSQL 9.2.4 或 9.2.23')
    before = fingerprint('agent_platform')
    dump = directory / 'newplatform.dump'
    with dump.open('wb') as output:
        run = subprocess.run(['docker', 'exec', CONTAINER, 'pg_dump', '-U', 'postgres',
            '-n', 'newplatform', '-Fc', '-Z0', '--no-owner', 'agent_platform'], stdout=output,
            stderr=subprocess.PIPE, timeout=120)
    if run.returncode:
        raise RuntimeError('数据库导出失败')
    # 恢复库采用时间戳唯一名；不包含 DROP/clean，碰撞立即失败。
    psql('agent_platform', 'CREATE DATABASE ' + database + ' OWNER newplatform_app;')
    with dump.open('rb') as source:
        run = subprocess.run(['docker', 'exec', '-i', CONTAINER, 'pg_restore', '-U', 'postgres',
            '-d', database, '--no-owner', '--role=newplatform_app', '--exit-on-error'], stdin=source,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120)
    if run.returncode:
        raise RuntimeError('独立数据库恢复失败，源库未修改')
    restored, after = fingerprint(database), fingerprint('agent_platform')
    identical = before == restored == after
    files = archive_files(directory, ['config', 'files', 'scripts', 'skills', 'archives', 'app',
                                      'storage-seaweed', 'storage-app/config'])
    vectors = vector_snapshot(directory, args.existing_snapshot)
    report = {'at': stamp, 'label': args.label, 'source': 'agentcode-postgres92/127.0.0.1:5432/agent_platform/newplatform',
              'serverVersionNum': version_num, 'restoreDatabase': database, 'backupDirectory': str(directory),
              'dump': {'bytes': dump.stat().st_size, 'sha256': sha(dump)},
              'legacyProjectionStableAndRestoredExactly': identical,
              'relationalBusinessTablesRestoreVerified': False,
              'verificationBoundary': '此脚本只对账旧platform_record投影；当前关系业务表的恢复一致性未由此标志核验',
              'sourceBefore': before,
              'restored': restored, 'sourceAfter': after, 'files': files, 'qdrant': vectors,
              'qdrantBoundary': '此工具保留旧隔离Qdrant 127.0.0.1:16333快照逻辑，与主应用云端Qdrant无关，不对云端集合执行全量快照写入',
              's3Boundary': '文件目录备份含SeaweedFS数据；一致性和逐对象可读性在停写后的最终备份核对'}
    (directory / 'manifest.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    evidence = ROOT / 'evidence' / 'relational'
    evidence.mkdir(parents=True, exist_ok=True)
    (evidence / (stamp + '_' + args.label + '_backup.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    if args.label == 'final' and not identical:
        raise RuntimeError('最终备份期间旧投影表有写入，禁止继续切换')
    print(json.dumps({'marker': 'RELATIONAL_BACKUP_RESTORE_OK', 'restoreDatabase': database,
        'legacyProjectionStableAndRestoredExactly': identical,
        'relationalBusinessTablesRestoreVerified': False,
        'legacyProjectionRecords': sum(x['total'] for x in restored['counts']),
        'files': files['files'], 'collections': vectors['collections'], 'manifest': str(directory / 'manifest.json')}, ensure_ascii=False))


if __name__ == '__main__':
    main()
