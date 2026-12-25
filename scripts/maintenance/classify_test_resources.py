#!/usr/bin/env python3
"""将已核实脚本命名规则转换成精确资源清单，不在删除阶段运行模糊匹配。"""
from pathlib import Path
import json
import re

ROOT = Path(__file__).resolve().parents[2]
RULES = [
    (r'^accept-run-', 'scripts/verification/runtime/accept_runtime.py'),
    (r'^accept-know-', 'scripts/verification/knowledge/acceptance.py'),
    (r'^accept-cap-', 'scripts/verification/capabilities/acceptance.py'),
    (r'^gap-knowledge-', 'scripts/verification/gaps/knowledge_attachment_race.jsh'),
    (r'^gap-', 'scripts/verification/gaps/'),
    (r'^验收-', 'scripts/verification/platform_acceptance.py'),
    (r'^开放平台验收-', 'scripts/verification/open-platform/acceptance_api.py'),
    (r'^资源补齐验收-', 'scripts/verification/gaps/resources-api.py'),
    (r'^补齐验收-', 'scripts/verification/gaps/workbench_http.py'),
    (r'^浏览器验收-', 'scripts/verification/browser/platform-web.mjs'),
    (r'^restart-http-', 'scripts/verification/relational/runtime_restart_http.py'),
]
# 真实平台使用助手及用户草稿依赖优先保护，不因早期验收名称被清理。
PROTECTED = {
    '0d082793-aa86-4284-b830-78a0f5eafcb5', 'd9061c5f-a240-4c5f-83f0-4007235675f8',
    '050c4fb2-399b-44e2-ac1a-0f90bf919454', '5484ff86-679f-4b0a-9dcf-14fee331bc2a',
    '411642a9-cdb8-4418-bdb4-e5793c870d9c', '1a456466-1160-4c9b-a3a8-3dde2a97ae3a',
}


def main():
    """固定本轮盘点集合、保留依赖闭包，并报告未能识别的内容。"""
    source = ROOT / 'evidence/usable-resources/inventory/resources-before.json'
    rows = json.loads(source.read_text())
    protected = set(PROTECTED)
    by_id = {row['id']: row for row in rows}
    while True:
        dependencies = {dependency for identity in protected for dependency in by_id.get(identity, {}).get('bindings', [])}
        if dependencies.issubset(protected):
            break
        protected.update(dependencies)
    candidates, retained, uncertain = [], [], []
    for row in rows:
        if row['id'] in protected:
            retained.append(row)
            continue
        reason = '用户明确要求删除手工知识库“测试”' if row['id'] == '820d9255-aecc-4726-8343-1e8436992cb6' else None
        if not reason:
            for pattern, script in RULES:
                assert (ROOT / script).exists(), script
                if re.search(pattern, row['name']) or re.search(pattern, row['id']):
                    reason = script
                    break
        (candidates if reason else uncertain).append({**row, **({'provenance': reason} if reason else {})})
    result = {'protectedIds': sorted(protected), 'candidates': candidates, 'retained': retained, 'uncertain': uncertain}
    (source.parent / 'resource-candidates.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({'marker': 'RESOURCE_CLEANUP_CLASSIFIED', 'candidates': len(candidates), 'retained': len(retained), 'uncertain': len(uncertain)}, ensure_ascii=False))


if __name__ == '__main__':
    main()
