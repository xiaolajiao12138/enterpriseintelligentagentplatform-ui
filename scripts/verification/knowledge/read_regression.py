#!/usr/bin/env python3
"""定向验证文件句柄迁移后的解析、真实OCR及带附件Run，不重复整套知识验收。"""
from pathlib import Path
import argparse
import hashlib
import importlib.util
import json
import sys
import uuid


def main():
    """只创建accept-know合成资源，复用已发布真实模型，不启停服务或修改源码。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    parser.add_argument('--baseline-report', type=Path, required=True)
    parser.add_argument('--vision-report', type=Path, required=True)
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('knowledge_acceptance', Path(__file__).with_name('acceptance.py'))
    api = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(api)
    baseline = json.loads(args.baseline_report.read_text())
    vision_report = json.loads(args.vision_report.read_text())
    assert baseline['failed'] == 0 and vision_report['failed'] == 0
    assert baseline['prefix'].startswith('accept-know-') and vision_report['prefix'].startswith('accept-know-')
    evidence = api.EVIDENCE / 'read-regression'
    evidence.mkdir(parents=True, exist_ok=True)
    source_paths = [api.ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge' / name
                    for name in ('KnowledgeService.java', 'FileService.java', 'KnowledgeController.java')]
    source_paths += sorted((source_paths[0].parent / 'storage').glob('*.java'))
    source_paths += [api.ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/runtime/AgentExecution.java']

    def hashes():
        """冻结输入状态，结束时核对本次验证期间相关源码没有变化。"""
        return {str(path.relative_to(api.ROOT)): hashlib.sha256(path.read_bytes()).hexdigest() for path in source_paths}

    source_hashes = hashes()
    jar_path = api.ROOT / 'server/target/newplatform-server-1.0.0.jar'
    jar_sha = hashlib.sha256(jar_path.read_bytes()).hexdigest()
    summary = {}

    def save_report():
        """证据仅保留ID、布尔断言和摘要，不落模型正文、cookie或凭证。"""
        report = {'prefix': api.PREFIX, 'baseline': str(args.baseline_report), 'visionBaseline': str(args.vision_report),
                  'created': api.CREATED, 'checks': api.CHECKS, 'requests': api.REQUESTS, 'summary': summary,
                  'sourceSha256': source_hashes, 'jarSha256': jar_sha,
                  'passed': sum(check['status'] == 'PASSED' for check in api.CHECKS),
                  'failed': sum(check['status'] == 'FAILED' for check in api.CHECKS),
                  'boundary': '默认本地存储后端；真实Embedding、qwen3-vl-plus视觉与Run，本地Qdrant16333。'
                              '覆盖KnowledgeService五处openReadable/openSource调用；S3实物后端由独立负责人验收。'}
        (evidence / ('result-' + api.STAMP + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')

    api.save_report = save_report
    try:
        admin = api.Client(args.base_url, 'admin')
        admin.login()
        embedding = baseline['created']['embedding']
        vision = vision_report['created']['real-vision-model']
        knowledge = api.publish(admin, api.create_resource(admin, 'KNOWLEDGE', 'read-regression', {
            'embeddingModelId': embedding, 'ocrModelId': vision, 'chunkSize': 256, 'chunkOverlap': 40,
            'qdrantUrl': 'http://127.0.0.1:16333', 'qdrantCredentialRef': '', 'keywordFallback': False}, [embedding, vision]))
        scanned = admin.upload(api.FIXTURES / 'accept-know-scanned.pdf')
        file_ids = {kind: baseline['created']['uploaded'][kind] for kind in ('txt', 'docx', 'png')}
        file_ids['scanned-pdf'] = scanned['id']
        summary['fileIds'] = file_ids
        for kind, file_id in file_ids.items():
            document, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents', {'fileId': file_id})
            api.CREATED[kind + '-document'] = document['id']
        documents = api.wait_documents(admin, knowledge['id'])
        api.check('all-four-sources-indexed', len(documents) == 4 and all(doc['status'] == 'INDEXED' for doc in documents),
                  {'documents': [{key: doc.get(key) for key in ('id', 'fileId', 'status', 'chunkCount', 'errorCode', 'error')}
                                 for doc in documents]})
        for kind, file_id in file_ids.items():
            document = next(doc for doc in documents if doc['fileId'] == file_id)
            chunks, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + document['id'] + '/chunks')
            text = ' '.join(chunk.get('text', '') for chunk in chunks).lower()
            expected = ('深圳能源集团', '南山发电厂') if kind in ('txt', 'docx') else ('shenzhen', 'nanshan')
            api.check('real-source-text-' + kind, bool(chunks) and all(word in text for word in expected),
                      {'documentId': document['id'], 'chunkCount': len(chunks), 'expectedKeywordsFound': all(word in text for word in expected),
                       'pages': [chunk.get('page') for chunk in chunks]})
            if kind == 'scanned-pdf':
                api.check('scanned-pdf-ocr-page-retained', {chunk.get('page') for chunk in chunks} == {1})
        result, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/search', {'query': '深圳能源集团南山发电厂', 'topK': 20})
        items = result.get('items', [])
        api.check('new-index-real-vector-search', result.get('mode') == 'VECTOR' and bool(items)
                  and all(item.get('fileId') in file_ids.values() for item in items),
                  {'mode': result.get('mode'), 'itemCount': len(items), 'sourceFileIds': sorted({item.get('fileId') for item in items})})
        # 输入不含材料中的电厂或城市名称，真实模型必须通过fileContext解析附件获得答案。
        session, _ = admin.request('POST', '/api/sessions', {'title': api.PREFIX + '-attachments', 'agentId': vision})
        api.CREATED['attachment-session'] = session['id']
        events = admin.sse('/api/sessions/' + session['id'] + '/runs', {'resourceId': vision,
            'input': '仅根据我上传的材料，回答其中电厂的中文名称和所在城市。不要使用工具，不超过二十个字。',
            'attachmentIds': [file_ids['txt'], file_ids['docx']], 'clientRequestId': str(uuid.uuid4())})
        run_id = next(payload['runId'] for _, payload in events if payload.get('runId'))
        api.CREATED['attachment-run'] = run_id
        run, _ = admin.request('GET', '/api/runs/' + run_id)
        output = run.get('result', {}).get('text', '')
        api.check('attachment-run-completed', run.get('status') == 'COMPLETED',
                  {'runId': run_id, 'status': run.get('status'), 'errorCode': run.get('errorCode'), 'eventTypes': [event for event, _ in events]})
        api.check('file-context-real-material-answer', '南山' in output and '深圳' in output,
                  {'runId': run_id, 'plantFound': '南山' in output, 'cityFound': '深圳' in output, 'outputCharacters': len(output)})
        api.check('verified-source-state-stable', hashes() == source_hashes
                  and hashlib.sha256(jar_path.read_bytes()).hexdigest() == jar_sha)
        save_report()
        print('KNOWLEDGE_READ_REGRESSION_PASSED checks=' + str(len(api.CHECKS)), flush=True)
    except Exception as error:
        api.CHECKS.append({'name': 'fatal', 'status': 'FAILED', 'details': {'type': type(error).__name__, 'message': str(error)}})
        save_report()
        print('KNOWLEDGE_READ_REGRESSION_FAILED ' + type(error).__name__ + ': ' + str(error), file=sys.stderr, flush=True)
        raise SystemExit(1)


if __name__ == '__main__':
    main()
