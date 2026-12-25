#!/usr/bin/env python3
"""通过真实平台API创建可重复使用的体验助手；凭证仅使用已配置引用。"""
import hashlib
import http.cookiejar
import json
from pathlib import Path
import time
import urllib.error
import urllib.request
import uuid

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'evidence/acceptance/demo'
OUT.mkdir(parents=True, exist_ok=True)
CHECKPOINT = OUT / 'resources.json'
state = json.loads(CHECKPOINT.read_text()) if CHECKPOINT.exists() else {}
client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))


def request(method, path, body=None, content_type='application/json'):
    """仅持有内存Cookie；失败只报告状态码和业务错误码。"""
    data = body if isinstance(body, bytes) else None if body is None else json.dumps(body, ensure_ascii=False).encode()
    req = urllib.request.Request('http://127.0.0.1:18080/api' + path, data=data, method=method,
                                 headers={'Accept': 'application/json', 'Content-Type': content_type})
    try:
        with client.open(req, timeout=30) as response:
            result = response.read()
            return json.loads(result) if result else None
    except urllib.error.HTTPError as error:
        payload = json.loads(error.read())
        raise RuntimeError(f'{method} {path}: {error.code} {payload.get("code")}') from None


def save():
    """记录可分享的资源标识，不包含任何凭证。"""
    CHECKPOINT.write_text(json.dumps(state, ensure_ascii=False, indent=2) + '\n')


def resource(key, kind, name, config, bindings=()):
    """只创建专用体验资源，重跑沿用记录，避免改变验收资源的发布版本。"""
    if key not in state:
        value = request('POST', '/resources', {'type': kind, 'name': name, 'ownerOrgId': 'group',
            'description': '平台快速体验专用资源，使用真实模型与平台使用说明，不包含企业业务资料。',
            'config': config, 'bindings': list(bindings)})
        state[key] = value['id']
        save()
    value = request('GET', '/resources/' + state[key])
    if value['status'] != 'PUBLISHED':
        request('POST', '/resources/' + state[key] + '/publish')
    return state[key]


def main():
    """初始化体验文档和知识助手，并等待真实向量入库完成。"""
    request('POST', '/auth/login', {'userId': 'admin'})
    chat = resource('chatModelId', 'MODEL', '体验 · DeepSeek 对话', {
        'baseUrl': 'https://aiapi.sec.com.cn/ms-p56hcv4q', 'chatPath': '/v1/chat/completions',
        'model': 'DeepSeek-V4-FLASH', 'credentialRef': 'model.chat.apiKey', 'capabilities': ['CHAT'],
        'maxTokens': 700, 'temperature': 0.1, 'timeoutSeconds': 120})
    embedding = resource('embeddingModelId', 'MODEL', '体验 · 语义检索', {
        'baseUrl': 'https://dashscope.aliyuncs.com/compatible-mode/v1', 'model': 'text-embedding-v3',
        'credentialRef': 'FILE:model.embedding.apiKey', 'capabilities': ['EMBEDDING']})
    knowledge = resource('knowledgeId', 'KNOWLEDGE', '平台使用说明', {
        'embeddingModelId': embedding, 'chunkSize': 1000, 'chunkOverlap': 100,
        'qdrantUrl': 'http://127.0.0.1:16333', 'qdrantCredentialRef': '', 'keywordFallback': False}, [embedding])
    content = '''# 平台快速体验说明

本资料说明当前平台的操作方式，仅用于体验，不包含企业业务数据。

## 智能工作台
选择已发布智能体或流程，输入问题，可以上传附件。回答逐步显示，右侧记录模型和工具的实际执行事件。关闭页面后任务继续，重新进入可观察原任务，避免重复发起。停止按钮取消本次运行。

## 资源授权
按组织分配资源时，默认仅覆盖本级组织。需要同时覆盖部门或子公司时，分配者显式选择包含下级组织。指定个人授权与组织授权取并集。
获得智能体使用权，可以通过该智能体使用它绑定的知识库、模型、工具等依赖；这不授予独立查看依赖配置、编辑依赖或下载知识原文的权限。上述独立操作需要另行授权。业务系统自己的数据权限仍有效。

## 知识与个人记忆
知识中心将文档解析、切片后使用Embedding和Qdrant检索，回答可带来源。个人中心支持显式保存、更正和遗忘个人记忆，个人内容不会自动向组织共享。

## 归档和保留
运行与治理页面允许管理员分别配置会话、文件、知识版本、用量和审计五类保留天数。0表示永久保留。正数到期后生成只读归档副本，在线原文、文件、用量和审计仍保留，不删除数据，不释放在线空间。

## 平台建设
资源与应用用于维护Agent、Tool、Skill、MCP、模型；流程画布支持条件、并行、人工输入和能力节点；自动化任务支持单次、间隔和cron计划。模型和工具地址与凭证需要由维护人员正确配置。
'''
    if 'fileId' not in state:
        filename = '平台快速体验说明.md'
        boundary = 'demo-' + uuid.uuid4().hex
        body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{filename}"\r\n'
                'Content-Type: text/markdown\r\n\r\n').encode() + content.encode() + f'\r\n--{boundary}--\r\n'.encode()
        uploaded = request('POST', '/files', body, 'multipart/form-data; boundary=' + boundary)
        state['fileId'] = uploaded['id']
        state['documentSha256'] = hashlib.sha256(content.encode()).hexdigest()
        save()
    if 'documentId' not in state:
        document = request('POST', f'/knowledge-spaces/{knowledge}/documents', {'fileId': state['fileId']})
        state['documentId'] = document['id']
        save()
    for _ in range(90):
        documents = request('GET', f'/knowledge-spaces/{knowledge}/documents')
        document = next(item for item in documents if item['id'] == state['documentId'])
        if document['status'] == 'INDEXED':
            break
        if document['status'] in ['FAILED', 'INTERRUPTED']:
            raise RuntimeError('DEMO_INDEX_FAILED: ' + document['status'])
        time.sleep(1)
    else:
        raise TimeoutError('DEMO_INDEX_TIMEOUT')
    agent = resource('agentId', 'AGENT', '平台使用助手', {
        'modelId': chat, 'maxSteps': 6,
        'systemPrompt': '你是平台使用助手。回答平台功能、授权或操作问题前，必须先调用绑定的“平台使用说明”检索工具。依据检索结果用简洁中文回答，附上文档名称作为来源。没有依据时说明信息不足。'}, [chat, knowledge])
    if 'grantId' not in state:
        grant = request('POST', '/resource-grants', {'resourceId': agent, 'subjectType': 'ORG',
            'subjectId': 'group', 'orgScope': 'SUBTREE', 'actions': ['USE']})
        state['grantId'] = grant['id']
        save()
    request('POST', '/resources/' + agent + '/favorite', {'favorite': True})
    state.update(documentStatus=document['status'], chunkCount=document['chunkCount'],
        webUrl='http://127.0.0.1:15173/workbench?resource=' + agent)
    save()
    print('DEMO_PREPARED ' + json.dumps(state, ensure_ascii=False))


if __name__ == '__main__':
    main()
