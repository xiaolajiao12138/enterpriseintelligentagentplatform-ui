#!/usr/bin/env python3
"""核对最终运行产物、证据对应源码、SQL兼容与凭证泄漏，不修改业务数据。"""
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'evidence/acceptance'


def digest(path):
    """以实际文件字节生成交付摘要。"""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    """不输出秘密值；所有结论同时写入JSON并用退出码反映。"""
    checks = []

    def check(name, value, details=None):
        checks.append({'name': name, 'status': 'PASS' if value else 'FAIL', 'details': details or {}})

    for _ in range(30):
        try:
            with urllib.request.urlopen('http://127.0.0.1:18080/api/health', timeout=2) as r:
                health = json.load(r)
            break
        except Exception:
            time.sleep(1)
    else:
        raise RuntimeError('BACKEND_HEALTH_TIMEOUT')
    check('backend-up-isolated-schema', health.get('status') == 'UP' and health.get('schema') == 'newplatform', health)
    with urllib.request.urlopen('http://127.0.0.1:15173', timeout=5) as r:
        check('frontend-served', r.status == 200 and b'/src/main.ts' in r.read())
    jar = digest(ROOT / 'runtime/app/newplatform-server-1.0.0.jar')
    build_jar = digest(ROOT / 'server/target/newplatform-server-1.0.0.jar')
    check('running-copy-equals-built-and-accepted-jar', jar == build_jar == 'ec25f5a599766f071b1c66279f1c9a847298ee9744d4f1ae5ac7305a9eee11bd', {'sha256': jar})
    check('build-marker-and-package-success', 'NEWPLATFORM_BUILD_PASSED' in (ROOT / 'evidence/build/final-build.log').read_text()
          and 'BUILD SUCCESS' in (ROOT / 'evidence/build/server.log').read_text()
          and (ROOT / 'web/dist/index.html').is_file())
    stop = (OUT / 'runtime/final-stop.log').read_text()
    check('stop-waited-for-both-processes', '已确认退出 frontend' in stop and '已确认退出 backend' in stop)
    log = (ROOT / 'runtime/logs/backend.log').read_bytes()
    check('new-log-has-no-nul-holes', b'\0' not in log, {'bytes': len(log)})
    check('previous-log-preserved', bool(list((ROOT / 'runtime/logs').glob('backend-*.log'))))
    source_reports = [
        ('evidence/acceptance/runtime/post-restart-verification.json', 'productionSourceSha256'),
        ('evidence/acceptance/knowledge/read-regression/result-20261023-202035-9e4dae.json', 'sourceSha256'),
        ('evidence/acceptance/storage/delivery.json', 'sourceSha256'),
        ('evidence/acceptance/capabilities/review-fixes/current/result.json', 'sourceSha256')]
    checked, drift = 0, []
    for report, key in source_reports:
        data = json.loads((ROOT / report).read_text())
        values = data.get(key, {})
        for name, expected in values.items():
            path = Path(name)
            path = path if path.is_absolute() else ROOT / path
            if '/server/src/' not in str(path):
                continue
            checked += 1
            if not path.is_file() or digest(path) != expected:
                drift.append(str(path.relative_to(ROOT)))
    check('verified-backend-sources-unchanged', checked >= 20 and not drift, {'hashesChecked': checked, 'drift': drift})
    forbidden = re.compile(r'\bJSONB\b|\bON\s+CONFLICT\b|\bSKIP\s+LOCKED\b|FILTER\s*\(\s*WHERE|\bLATERAL\b|GENERATED\s+.*?\bAS\s+IDENTITY\b|CREATE\s+INDEX\s+IF\s+NOT\s+EXISTS|ADD\s+COLUMN\s+IF\s+NOT\s+EXISTS', re.I)
    sql_paths = list((ROOT / 'db').glob('*.sql')) + list((ROOT / 'server/src/main/resources/mapper').rglob('*.xml'))
    hits = [str(p.relative_to(ROOT)) for p in sql_paths if forbidden.search(p.read_text())]
    check('postgres92-syntax-scan', not hits, {'files': len(sql_paths), 'hits': hits})
    check('no-java-test-classes-added', not list((ROOT / 'server/src/test').rglob('*.java')))

    # 只比较实际提供商凭证与数据库密码；合成fixture凭证不是企业秘密扫描依据。
    secrets = set()
    private = ROOT / 'runtime/config/discovered-secrets.json'
    if private.exists():
        values = json.loads(private.read_text()).get('credentials', {})
        secrets.update(v.encode() for v in values.values() if isinstance(v, str) and len(v) >= 8)
    env = ROOT / 'runtime/config/local.env'
    for line in env.read_text().splitlines():
        if line.startswith('NEWPLATFORM_DB_PASSWORD='):
            parts = shlex.split(line.split('=', 1)[1])
            if parts and len(parts[0]) >= 8:
                secrets.add(parts[0].encode())
    extensions = {'.java', '.xml', '.yml', '.yaml', '.md', '.sh', '.py', '.jsh', '.mjs', '.js', '.ts', '.vue', '.css', '.json', '.log', '.txt', '.sql'}
    candidates = set()
    for directory in ['server/src', 'web/src', 'web/scripts', 'scripts', 'db', 'docs', 'evidence/acceptance', 'evidence/build', 'evidence/web', 'runtime/logs']:
        candidates.update(p for p in (ROOT / directory).rglob('*') if p.is_file() and p.suffix in extensions and p.stat().st_size < 30_000_000)
    candidates.update(ROOT / p for p in ['README.md', 'server/pom.xml', 'web/package.json', 'web/vite.config.ts'])
    matched = []
    for p in candidates:
        data = p.read_bytes()
        if any(secret in data for secret in secrets):
            matched.append(str(p.relative_to(ROOT)))
    scan = {'filesScanned': len(candidates), 'credentialValuesCompared': len(secrets), 'matchingPaths': sorted(matched),
            'scope': 'actual provider credentials and main database password; synthetic fixture values excluded',
            'status': 'PASS' if secrets and not matched else 'FAIL'}
    (OUT / 'credential-scan.json').write_text(json.dumps(scan, ensure_ascii=False, indent=2) + '\n')
    check('credential-scan', bool(secrets) and not matched, scan)
    private_files = [p for p in (ROOT / 'runtime/config').iterdir() if p.is_file() and p.suffix in ('.json', '.env')]
    check('private-config-permissions', all(p.stat().st_mode & 0o077 == 0 for p in private_files), {'filesChecked': len(private_files)})
    source_paths = list((ROOT / 'server/src').rglob('*')) + list((ROOT / 'web/src').rglob('*'))
    source_paths += [ROOT / p for p in ['server/pom.xml', 'web/package.json', 'web/package-lock.json', 'web/vite.config.ts', 'scripts/build.sh', 'scripts/start.sh', 'scripts/stop.sh']]
    manifest = {str(p.relative_to(ROOT)): digest(p) for p in source_paths if p.is_file()}
    (OUT / 'final-source-manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
    report = {'checkedAt': time.strftime('%Y-%m-%dT%H:%M:%S%z'), 'cwd': str(ROOT),
        'command': '/usr/bin/python3 scripts/verification/final_verify.py', 'jarSha256': jar,
        'backendPid': (ROOT / 'runtime/pids/backend.pid').read_text().strip(),
        'frontendPid': (ROOT / 'runtime/pids/frontend.pid').read_text().strip(),
        'frontendIndexSha256': digest(ROOT / 'web/dist/index.html'), 'sourceManifestFiles': len(manifest),
        'checks': checks, 'passed': sum(c['status'] == 'PASS' for c in checks),
        'failed': sum(c['status'] == 'FAIL' for c in checks)}
    report['exitCode'] = 0 if report['failed'] == 0 else 1
    (OUT / 'final-verification.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('FINAL_VERIFICATION ' + json.dumps({k: report[k] for k in ['passed', 'failed', 'exitCode', 'jarSha256']}, ensure_ascii=False))
    return report['exitCode']


if __name__ == '__main__':
    raise SystemExit(main())
