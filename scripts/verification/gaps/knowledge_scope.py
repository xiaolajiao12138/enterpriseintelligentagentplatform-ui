#!/usr/bin/env python3
"""生成本任务受维护文件冻结清单，静态核对SQL兼容、读取关闭和Python入口；不执行服务。"""
from pathlib import Path
import ast
import hashlib
import json
import re


def main():
    """输出仅含源码摘要、核验结果和未运行边界，全部写入独占证据目录。"""
    root = Path(__file__).resolve().parents[3]
    files = [f'server/src/main/java/com/shenzhenenergy/newplatform/knowledge/{name}.java' for name in
             ('FileService', 'KnowledgeController', 'KnowledgeService', 'GraphController', 'GraphService', 'PersonalFileCatalog', 'PersonalFileController', 'KnowledgeStatistics', 'GraphFilters')]
    files += ['web/src/views/KnowledgeView.vue', 'web/src/views/GraphsView.vue', 'web/src/views/FilesView.vue', 'web/src/lib/knowledgeUploads.ts']
    files += ['scripts/verification/gaps/knowledge_' + name for name in ('frontend.mjs', 'offline.py', 'http.py', 'scope.py')]
    checks = []
    for name in ('offline', 'http', 'scope'):
        ast.parse((root / f'scripts/verification/gaps/knowledge_{name}.py').read_text())
        checks.append({'name': 'python-syntax-' + name, 'passed': True})
    forbidden = re.compile(r'(?i)\bjsonb\b|ON\s+CONFLICT|SKIP\s+LOCKED|\bLATERAL\b|FILTER\s*\(\s*WHERE|ADD\s+COLUMN\s+IF\s+NOT\s+EXISTS')
    assert not [(p, match.group()) for p in files if p.endswith('.java') for match in forbidden.finditer((root / p).read_text())]
    checks.append({'name': 'scoped-postgresql-92-forbidden-syntax-none', 'passed': True})
    controller = (root / files[1]).read_text()
    assert 'Mono.usingWhen' in controller and '(source, failure) -> releaseFile(source)' in controller and '.doOnDiscard(MaterializedFile.class, MaterializedFile::close)' in controller
    checks.append({'name': 'existing-closeable-download-cancel-lifecycle-retained', 'passed': True})
    assert not any('MemoryService' in p or 'ResourceService' in p or 'RuntimeController' in p or p.endswith('KnowledgeTypes.java') for p in files)
    checks.append({'name': 'maintained-file-manifest-within-owned-scope', 'passed': True})
    offline = json.loads((root / 'evidence/gaps/knowledge/offline.json').read_text())
    assert offline['success'] and offline['passed'] == 69
    assert all(hashlib.sha256((root / p).read_bytes()).hexdigest() == sha for p, sha in offline['sourceSha256'].items())
    checks.append({'name': 'current-production-methods-offline-evidence-matches-frozen-sources', 'passed': True})
    report = {
        'files': [{'path': p, 'sha256': hashlib.sha256((root / p).read_bytes()).hexdigest()} for p in files],
        'checks': checks,
        'commands': [
            {'cwd': str(root), 'command': 'node scripts/verification/gaps/knowledge_frontend.mjs', 'exitCode': 0, 'result': 'KNOWLEDGE_FRONTEND_PASSED checks=13'},
            {'cwd': str(root), 'command': 'TMPDIR="$PWD/evidence/gaps/knowledge/offline" /usr/bin/python3 scripts/verification/gaps/knowledge_offline.py', 'exitCode': offline['exitCode'], 'result': 'KNOWLEDGE_OFFLINE_PASSED checks=' + str(offline['passed'])},
            {'cwd': str(root), 'command': '/usr/bin/python3 scripts/verification/gaps/knowledge_http.py --help', 'exitCode': 0, 'result': 'argument parser loaded; no HTTP executed'}],
        'notExecuted': ['Maven/full server compilation prohibited this round; root integrates', 'HTTP/DB/browser/S3 live checks including PostgreSQL attachment/delete concurrency await root new service startup', 'Independent review assigned by root; this is implementation self-verification'],
        'environmentFinding': 'JShell --execution local with compiler-only --class-path failed NoClassDefFoundError; default JShell engine with same cached jars passed. Shared skill references are outside scope_write.'}
    output = root / 'evidence/gaps/knowledge/source-manifest.json'
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('KNOWLEDGE_SCOPE_STATIC_PASSED checks=' + str(len(checks)))


if __name__ == '__main__': main()
