#!/usr/bin/env python3
"""隔离S3验收共用协议及数据库工具，不输出秘密、cookie或签名。"""
from pathlib import Path
import datetime
import hashlib
import hmac
from http.cookiejar import CookieJar
import json
import subprocess
import urllib.error
import urllib.parse
import urllib.request

ROOT = Path(__file__).resolve().parents[3]
APP = ROOT / 'runtime/storage-app'
EVIDENCE = ROOT / 'evidence/acceptance/storage'
BASE = 'http://127.0.0.1:19131'
COMMANDS = []


def http(method, path, body=None, opener=None, headers=None):
    """应用请求固定独立端口，返回状态与正文供断言，不保存cookie。"""
    assert path.startswith('/api/')
    headers = dict(headers or {})
    if isinstance(body, dict):
        headers['Content-Type'] = 'application/json'
        body = json.dumps(body).encode()
    request = urllib.request.Request(BASE + path, data=body, headers=headers, method=method)
    try:
        response = (opener or urllib.request).open(request, timeout=90) if opener else urllib.request.urlopen(request, timeout=90)
    except urllib.error.HTTPError as failure:
        response = failure
    with response:
        raw = response.read()
        return response.code, raw, dict(response.headers)


def json_http(method, path, body=None, opener=None):
    """只解析当前验收所需响应，错误仍保留真实HTTP状态。"""
    status, raw, _ = http(method, path, body, opener)
    return status, json.loads(raw) if raw else {}


def client(user):
    """模拟身份的cookie只留在本进程内存，不能用X-User-Id绕过服务身份。"""
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))
    status, _ = json_http('POST', '/api/auth/login', {'userId': user}, opener)
    assert status == 200, '隔离应用登录失败'
    return opener


def upload(opener, name, content):
    """真实multipart上传，不直接写入应用files目录。"""
    boundary = 'newplatform-storage-boundary'
    body = ('--' + boundary + '\r\nContent-Disposition: form-data; name="file"; filename="' + name
            + '"\r\nContent-Type: application/octet-stream\r\n\r\n').encode() + content + ('\r\n--' + boundary + '--\r\n').encode()
    status, raw, _ = http('POST', '/api/files', body, opener, {'Content-Type': 'multipart/form-data; boundary=' + boundary})
    return status, json.loads(raw)


def s3(method, bucket, key='', content=b''):
    """用标准SigV4操作本任务真实S3服务；签名与凭证只在内存中，不保存到证据。"""
    assert bucket.startswith('newplatform-storage-')
    credential = json.loads((APP / 'config/secrets.json').read_text())
    access, secret = credential['storage.s3.access'], credential['storage.s3.secret']
    now = datetime.datetime.now(datetime.timezone.utc)
    stamp, date = now.strftime('%Y%m%dT%H%M%SZ'), now.strftime('%Y%m%d')
    host = '127.0.0.1:19130'
    path = '/' + urllib.parse.quote(bucket + ('/' + key if key else ''), safe='/~')
    payload = hashlib.sha256(content).hexdigest()
    canonical_headers = 'host:' + host + '\nx-amz-content-sha256:' + payload + '\nx-amz-date:' + stamp + '\n'
    signed_headers = 'host;x-amz-content-sha256;x-amz-date'
    canonical = '\n'.join((method, path, '', canonical_headers, signed_headers, payload))
    scope = date + '/us-east-1/s3/aws4_request'
    string_to_sign = '\n'.join(('AWS4-HMAC-SHA256', stamp, scope, hashlib.sha256(canonical.encode()).hexdigest()))
    signing_key = ('AWS4' + secret).encode()
    for value in (date, 'us-east-1', 's3', 'aws4_request'):
        signing_key = hmac.new(signing_key, value.encode(), hashlib.sha256).digest()
    signature = hmac.new(signing_key, string_to_sign.encode(), hashlib.sha256).hexdigest()
    headers = {'x-amz-date': stamp, 'x-amz-content-sha256': payload,
               'Authorization': 'AWS4-HMAC-SHA256 Credential=' + access + '/' + scope + ', SignedHeaders='
                                + signed_headers + ', Signature=' + signature}
    request = urllib.request.Request('http://' + host + path, data=content if method == 'PUT' else None,
                                     headers=headers, method=method)
    try:
        response = urllib.request.urlopen(request, timeout=90)
    except urllib.error.HTTPError as failure:
        response = failure
    with response:
        return response.code, response.read()


def psql(sql, values=None):
    """固定已授权隔离数据库，psql变量转义合成本轮ID及JSON，不修改表结构。"""
    command = ['docker', 'exec', '-i', 'agentcode-postgres92', 'psql', '-X', '-A', '-t', '-v', 'ON_ERROR_STOP=1',
               '-U', 'postgres', '-d', 'newplatform_s3_acceptance']
    for key, value in (values or {}).items():
        command.extend(['-v', key + '=' + str(value)])
    result = subprocess.run(command, input=sql, text=True, capture_output=True, timeout=30)
    COMMANDS.append({'cwd': str(ROOT), 'command': command, 'stdin': sql, 'exit': result.returncode})
    if result.returncode:
        raise RuntimeError('隔离数据库操作失败，exit=' + str(result.returncode))
    return result.stdout.strip()


def row(kind, file_id):
    """读取一个合成投影，包括存储引用但不包含真实凭证。"""
    text = psql("SELECT payload FROM newplatform.platform_record WHERE kind=:'kind' AND id=:'id' AND status_cd='VALID';",
                {'kind': kind, 'id': file_id})
    return json.loads(text) if text else None


def save_row(kind, file_id, payload, create=False):
    """只写当前验收ID；用于旧元数据与崩溃窗口合成投影，不代表真实注入进程崩溃。"""
    values = {'kind': kind, 'id': file_id, 'payload': json.dumps(payload), 'owner': 'alice'}
    if create:
        sql = "INSERT INTO newplatform.platform_record(kind,id,owner_id,resource_id,payload) VALUES(:'kind',:'id',:'owner','',:'payload');"
    else:
        sql = "UPDATE newplatform.platform_record SET payload=:'payload',version=version+1 WHERE kind=:'kind' AND id=:'id';"
    psql(sql, values)


def source_hashes():
    """冻结与验收直接相关的生产源码摘要，不把未验证状态混入结果。"""
    base = ROOT / 'server/src/main/java/com/shenzhenenergy/newplatform/knowledge'
    paths = sorted((base / 'storage').glob('*.java')) + [base / name for name in
        ('FileService.java', 'KnowledgeTypes.java', 'KnowledgeController.java', 'KnowledgeService.java')]
    return {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest() for path in paths}
