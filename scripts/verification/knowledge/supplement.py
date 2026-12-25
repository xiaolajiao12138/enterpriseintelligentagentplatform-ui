#!/usr/bin/env python3
"""补验合成VISION/COHERE装配或真实DashScope重排，保持两类证据边界明确。"""
from pathlib import Path
import argparse
import importlib.util
import json
import os
import sys


def main():
    """复用本轮合成文件，仅创建独立accept-know资源；不启动服务或修改配置文件。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--mode', choices=('fixture-protocol', 'real-rerank', 'real-vision'), required=True)
    parser.add_argument('--baseline-report', type=Path, required=True)
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    parser.add_argument('--fixture-base', default='http://127.0.0.1:19090/v1')
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('knowledge_acceptance', Path(__file__).with_name('acceptance.py'))
    api = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(api)
    baseline = json.loads(args.baseline_report.read_text())
    assert baseline['prefix'].startswith('accept-know-')
    assert baseline['failed'] == 0
    evidence = api.EVIDENCE / args.mode
    evidence.mkdir(parents=True, exist_ok=True)

    def save_report():
        """固定记录当前模式，不把合成协议成功包装成提供商或视觉效果成功。"""
        report = {'mode': args.mode, 'prefix': api.PREFIX, 'baseline': str(args.baseline_report),
                  'created': api.CREATED, 'checks': api.CHECKS, 'requests': api.REQUESTS,
                  'passed': sum(check['status'] == 'PASSED' for check in api.CHECKS),
                  'failed': sum(check['status'] == 'FAILED' for check in api.CHECKS),
                  'boundary': 'VISION和COHERE使用本机合成HTTP/SSE fixture，只验证协议与装配；Embedding为真实提供商，Qdrant为真实隔离实例'
                              if args.mode == 'fixture-protocol' else
                              'VISION qwen3-vl-plus、Embedding与gte-rerank-v2均为真实DashScope提供商；检查PNG和扫描PDF识别关键词，Qdrant为真实隔离实例'
                              if args.mode == 'real-vision' else
                              'Embedding与gte-rerank-v2均为真实DashScope提供商，Qdrant为真实隔离实例'}
        (evidence / ('result-' + api.STAMP + '.json')).write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')

    api.save_report = save_report
    try:
        admin = api.Client(args.base_url, 'admin')
        admin.login()
        embedding, _ = admin.request('GET', '/api/resources/' + baseline['created']['embedding'])
        config = {'embeddingModelId': embedding['id'], 'chunkSize': 256, 'chunkOverlap': 40,
                  'qdrantUrl': os.environ.get('QDRANT_URL', 'http://127.0.0.1:16333'),
                  'qdrantCredentialRef': os.environ.get('QDRANT_CREDENTIAL_REF', ''), 'keywordFallback': False}
        bindings = [embedding['id']]
        if args.mode == 'fixture-protocol':
            rerank = api.publish(admin, api.create_resource(admin, 'MODEL', 'fixture-rerank', {
                'baseUrl': args.fixture_base, 'model': 'fixture-rerank', 'capabilities': ['RERANK'], 'rerankProtocol': 'COHERE'}))
            vision = api.publish(admin, api.create_resource(admin, 'MODEL', 'fixture-vision', {
                'baseUrl': args.fixture_base, 'model': 'fixture-vision', 'capabilities': ['VISION'], 'maxTokens': 256}))
            config.update({'rerankModelId': rerank['id'], 'ocrModelId': vision['id']})
            bindings.extend([rerank['id'], vision['id']])
        else:
            rerank = api.publish(admin, api.create_resource(admin, 'MODEL', 'real-rerank-model', {
                'baseUrl': 'https://dashscope.aliyuncs.com/api/v1', 'model': 'gte-rerank-v2',
                'capabilities': ['RERANK'], 'rerankProtocol': 'DASHSCOPE',
                'credentialRef': 'FILE:model.embedding.apiKey', 'timeoutSeconds': 90}))
            config['rerankModelId'] = rerank['id']
            bindings.append(rerank['id'])
            if args.mode == 'real-vision':
                vision = api.publish(admin, api.create_resource(admin, 'MODEL', 'real-vision-model', {
                    'baseUrl': 'https://dashscope.aliyuncs.com/compatible-mode/v1', 'model': 'qwen3-vl-plus',
                    'chatPath': '/chat/completions', 'capabilities': ['VISION'], 'maxTokens': 512,
                    'credentialRef': 'FILE:model.embedding.apiKey', 'timeoutSeconds': 120}))
                config['ocrModelId'] = vision['id']
                bindings.append(vision['id'])
        knowledge = api.publish(admin, api.create_resource(admin, 'KNOWLEDGE', args.mode, config, bindings))
        if args.mode in ('fixture-protocol', 'real-vision'):
            scanned = admin.upload(api.FIXTURES / 'accept-know-scanned.pdf')
            file_ids = [baseline['created']['uploaded']['png'], scanned['id']]
        else:
            file_ids = [baseline['created']['uploaded']['docx']]
        for file_id in file_ids:
            admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/documents', {'fileId': file_id})
        documents = api.wait_documents(admin, knowledge['id'])
        api.check(args.mode + '-documents-indexed', len(documents) == len(file_ids)
                  and all(document['status'] == 'INDEXED' for document in documents),
                  {'documents': [{key: document.get(key) for key in ('id', 'status', 'chunkCount', 'errorCode', 'error')}
                                 for document in documents]})
        if args.mode in ('fixture-protocol', 'real-vision'):
            for document in documents:
                chunks, _ = admin.request('GET', '/api/knowledge-spaces/' + knowledge['id'] + '/documents/' + document['id'] + '/chunks')
                if args.mode == 'fixture-protocol':
                    api.check('synthetic-ocr-chunks-' + document['id'], bool(chunks) and all(chunk.get('text') for chunk in chunks))
                else:
                    text = ' '.join(chunk.get('text', '') for chunk in chunks).lower()
                    api.check('real-ocr-recognized-source-' + document['id'], 'shenzhen' in text and 'nanshan' in text,
                              {'shenzhenFound': 'shenzhen' in text, 'nanshanFound': 'nanshan' in text,
                               'pages': [chunk.get('page') for chunk in chunks]})
        result, _ = admin.request('POST', '/api/knowledge-spaces/' + knowledge['id'] + '/search', {'query': '深圳能源集团', 'topK': 2})
        api.check(args.mode + '-rerank-scores-returned', result.get('mode') == 'VECTOR' and bool(result.get('items'))
                  and all(isinstance(item.get('rerankScore'), (int, float)) for item in result['items']),
                  {'mode': result.get('mode'), 'count': len(result.get('items', [])),
                   'scores': [item.get('rerankScore') for item in result.get('items', [])]})
        save_report()
        print('KNOWLEDGE_SUPPLEMENT_PASSED mode=' + args.mode + ' checks=' + str(len(api.CHECKS)), flush=True)
    except Exception as error:
        api.CHECKS.append({'name': 'fatal', 'status': 'FAILED', 'details': {'type': type(error).__name__, 'message': str(error)}})
        save_report()
        print('KNOWLEDGE_SUPPLEMENT_FAILED ' + type(error).__name__ + ': ' + str(error), file=sys.stderr, flush=True)
        raise SystemExit(1)


if __name__ == '__main__':
    main()
