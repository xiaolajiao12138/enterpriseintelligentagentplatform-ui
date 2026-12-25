#!/usr/bin/env python3
"""核对两项review修复的控制流；只做源码断言，不冒充Java运行或重启验收。"""
from pathlib import Path
import hashlib
import json

ROOT = Path(__file__).resolve().parents[3]
SOURCE = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge'
EVIDENCE = ROOT / 'evidence/acceptance/knowledge'


def method(source, start, end):
    """按明确相邻符号截取待检查方法，避免命中无关类中的相同字符串。"""
    return source.split(start, 1)[1].split(end, 1)[0]


def main():
    """记录当前文件摘要和关键控制流证据，保留动态验证缺口。"""
    knowledge = (SOURCE / 'KnowledgeService.java').read_text()
    graph = (SOURCE / 'GraphService.java').read_text()
    restart = method(knowledge, 'public void markInterrupted()', '/** 释放本模块')
    cleanup = method(knowledge, 'private void schedulePendingCleanup(', 'private Map<String, Object> vectorConfig(')
    extract = method(graph, 'public Flux<ServerSentEvent<Map<String, Object>>> extract(', 'private Map<String, Object> persistCandidates(')
    persist = method(graph, 'private Map<String, Object> persistCandidates(', 'private Map<String, Object> visible(')
    checks = {
        'restart_marks_index_interrupted_before_cleanup': restart.index('data.put("status", "INTERRUPTED")') < restart.index('schedulePendingCleanup(record)'),
        'restart_recovers_interrupted_pending_index': 'if ("INDEX".equals(Values.text(record.data(), "kind"))) schedulePendingCleanup(record)' in restart,
        'restart_only_submits_delete_index': 'else if ("DELETE_INDEX".equals(Values.text(record.data(), "kind"))) submit(record.id())' in restart and restart.count('submit(') == 1,
        'cleanup_skips_active_or_previous_active_collection': 'Values.text(activeIndex(r.data()), "collection")' in cleanup and cleanup.index('activeIndex(r.data())') < cleanup.index('String cleanupId'),
        'cleanup_id_is_per_failed_job': 'String cleanupId = failedJob.id() + ":cleanup"' in cleanup,
        'cleanup_create_is_under_job_lock': cleanup.index('store.locked("knowledge-cleanup:" + failedJob.id()') < cleanup.index('store.find("knowledge-job", cleanupId)') < cleanup.index('store.create("knowledge-job", cleanupId'),
        'cleanup_success_is_not_resubmitted': 'if (existing.isPresent()) return !"SUCCEEDED".equals(Values.text(existing.get().data(), "status"))' in cleanup and 'if (unfinished) submit(cleanupId)' in cleanup,
        'graph_snapshot_uses_actual_chunks': 'Map<String, Object> first = chunks.get(0).data()' in extract and 'Values.number(first, "sourceVersion", 1)' in extract and 'Values.text(first, "fileId")' in extract,
        'graph_snapshot_contains_generation': '"version", version, "fileId", fileId, "generation", generation' in extract,
        'graph_snapshot_frozen_before_model': extract.index('Map<String, Object> frozenSources = Map.copyOf(sourceSnapshots)') < extract.index('models.chat('),
        'graph_operation_and_persistence_use_same_snapshot': 'operation.put("sourceVersions", frozenSources)' in extract and 'persistCandidates(actor, graphId, id, sources, frozenSources,' in extract,
        'graph_candidates_never_reload_latest_source_version': 'withSources(' not in persist and 'sourceVersions(' not in persist and 'knowledge-document' not in persist,
        'graph_entities_and_relations_persist_snapshot': 'withSourceSnapshot(store.map(entity), sourceSnapshots)' in persist and 'withSourceSnapshot(store.map(relation), sourceSnapshots)' in persist,
        'graph_completed_uses_saved_full_data': 'withSourceSnapshot(store.map(entity), sourceSnapshots)).data()' in persist and 'withSourceSnapshot(store.map(relation), sourceSnapshots)).data()' in persist and 'return Map.of("entities", savedEntities, "relations", savedRelations)' in persist,
    }
    for name, passed in checks.items():
        print(('PASS ' if passed else 'FAIL ') + name)
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    report = {'kind': 'static-control-flow', 'checks': checks,
              'sources': {name: hashlib.sha256((SOURCE / name).read_bytes()).hexdigest()
                          for name in ('KnowledgeService.java', 'GraphService.java')},
              'notExecuted': ['Java编译由父代理统一执行', '重启后Qdrant清理和重复恢复需父代理受控重启验收',
                              '图谱SSE期间升级来源版本的API回归待服务可用后执行']}
    (EVIDENCE / 'review-regression-static.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    assert all(checks.values())
    print('KNOWLEDGE_REVIEW_STATIC_PASSED checks=' + str(len(checks)))


if __name__ == '__main__':
    main()
