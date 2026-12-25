#!/usr/bin/env python3
"""真实local/S3、HTTP授权与重启补偿验收；只使用已授权的独立库、端口和本轮UUID数据。"""
import hashlib
import json
import os
import secrets
import sys
import time
import urllib.request
import uuid
from common import ROOT, APP, EVIDENCE, BASE, COMMANDS, client, http, json_http, upload, s3, psql, row, save_row, source_hashes
from start_app import start


def main():
    """结果保存完整命令、退出码与源码摘要；任何断言失败均真实退出1，不把模拟崩溃投影说成真实崩溃。"""
    token = uuid.uuid4().hex
    bucket = 'newplatform-storage-' + token
    prefix = 'storage-accept-' + token
    output = EVIDENCE / ('result-' + time.strftime('%Y%m%d-%H%M%S') + '-' + token[:6] + '.json')
    report = {'cwd': str(ROOT), 'command': ['/usr/bin/python3', 'scripts/verification/storage/acceptance.py'],
        'prefix': prefix, 'bucket': bucket, 'provider': '真实SeaweedFS4.48，官方二进制，AWS SDK2.33.4通过应用实际调用',
        'database': 'newplatform_s3_acceptance', 'sourceSha256': source_hashes(), 'checks': [], 'apps': [],
        'boundaries': ['隔离库合成文件与STAGED投影，实际应用进程重启；未注入生产数据库故障',
                       '硬退出残留采用精确临时文件seed并真实重启；不是实际kill -9中断下载',
                       'S3兼容验证不代表AWS生产账户、跨地域或多副本验收']}

    def check(name, passed, details=None):
        report['checks'].append({'name': name, 'passed': bool(passed), 'details': details or {}})
        print(('PASS ' if passed else 'FAIL ') + name, flush=True)
        assert passed, name

    def download(opener, file_id, expected):
        status, content, _ = http('GET', '/api/files/' + file_id + '/download', opener=opener)
        return status == 200 and content == expected

    def no_reads():
        for _ in range(30):
            if not list((APP / 'file-materializations').glob('s3-*.read')):
                return True
            time.sleep(0.1)
        return False

    try:
        assert psql('SHOW server_version_num;') in ('90204', '90223')
        status, _ = s3('PUT', bucket)
        check('真实签名S3创建独立bucket', status in (200, 204))
        report['apps'].append(start('local', bucket, restart=True))
        alice = client('alice')
        local_content = (prefix + ' local historical\n').encode()
        status, local = upload(alice, 'historical.txt', local_content)
        check('默认local上传下载与SHA256', status == 200 and local['sha256'] == hashlib.sha256(local_content).hexdigest()
              and row('file', local['id'])['storage']['backend'] == 'local' and download(alice, local['id'], local_content))
        legacy = row('file', local['id'])
        legacy.pop('storage')
        save_row('file', local['id'], legacy)
        check('缺少storage的旧元数据仍读取local', download(alice, local['id'], local_content))

        report['apps'].append(start('s3', bucket, restart=True))
        alice, bob = client('alice'), client('bob')
        check('默认切换S3后历史local仍可下载', download(alice, local['id'], local_content))
        content_a, content_b = (prefix + ' alice document\n').encode(), (prefix + ' bob document\n').encode()
        status_a, file_a = upload(alice, 'shared.txt', content_a)
        status_b, file_b = upload(bob, 'shared.txt', content_b)
        assert status_a == 200 and status_b == 200
        stored_a, stored_b = row('file', file_a['id']), row('file', file_b['id'])
        reference = stored_a['storage']
        check('同名文件生成独立S3对象引用', reference['backend'] == 's3' and stored_b['storage']['backend'] == 's3'
              and reference['key'] != stored_b['storage']['key'] and file_a['id'] != file_b['id'])
        status, object_content = s3('GET', bucket, reference['key'])
        check('应用AWS SDK真实S3写入及字节SHA256', status == 200 and object_content == content_a
              and hashlib.sha256(object_content).hexdigest() == file_a['sha256'] and download(alice, file_a['id'], content_a))
        check('存储引用与凭证引用不泄露到文件响应', all(key not in file_a for key in ('storage', 'backend', 'endpoint',
              'bucket', 'key', 'accessKeyCredentialRef', 'secretKeyCredentialRef')))
        denied, error = json_http('GET', '/api/files/' + file_b['id'] + '/download', opener=alice)
        _, visible = json_http('GET', '/api/files', opener=alice)
        check('不同用户同名文件下载与列表隔离', denied == 403 and error.get('code') == 'PERMISSION_DENIED'
              and file_b['id'] not in [item['id'] for item in visible] and download(bob, file_b['id'], content_b))
        status, text, _ = http('GET', '/api/files/' + file_a['id'] + '/preview', opener=alice)
        check('S3文本预览解析并释放副本', status == 200 and prefix.encode() in text and no_reads())
        status, data, headers = http('GET', '/api/files/' + file_a['id'] + '/download', opener=alice, headers={'Range': 'bytes=0-7'})
        check('S3下载保留HTTP Range语义并释放副本', status == 206 and data == content_a[:8]
              and headers.get('Content-Range', '').startswith('bytes 0-7/') and no_reads())

        large = (prefix.encode() + b'0123456789abcdef') * 60000
        status, large_file = upload(alice, 'cancellation.bin', large)
        assert status == 200
        response = alice.open(BASE + '/api/files/' + large_file['id'] + '/download', timeout=90)
        response.read(128)
        response.close()
        for _ in range(100):
            if no_reads():
                break
            time.sleep(0.1)
        check('客户端提前关闭下载后临时副本释放', no_reads(), {'uploadedBytes': len(large), 'clientReadBytes': 128})

        corrupt = bytes([content_a[0] ^ 1]) + content_a[1:]
        assert s3('PUT', bucket, reference['key'], corrupt)[0] in (200, 204)
        status, error = json_http('GET', '/api/files/' + file_a['id'] + '/download', opener=alice)
        check('同长度损坏正文实际SHA256校验失败', status == 502 and error.get('code') == 'FILE_INTEGRITY_FAILED' and no_reads())
        assert s3('PUT', bucket, reference['key'], content_a)[0] in (200, 204)
        assert s3('DELETE', bucket, reference['key'])[0] in (200, 204)
        status, error = json_http('GET', '/api/files/' + file_a['id'] + '/download', opener=alice)
        check('S3丢失对象返回真实404且无残留', status == 404 and error.get('code') == 'NO_DATA' and no_reads())
        assert s3('PUT', bucket, reference['key'], content_a)[0] in (200, 204)

        missing_bucket = 'newplatform-storage-missing-' + token
        # SeaweedFS支持PUT隐式建bucket，不能用不存在bucket伪造失败；用未被服务授权的凭证引用真实验证403。
        secret_file = APP / 'config/secrets.json'
        secret_values = json.loads(secret_file.read_text())
        secret_values['storage.s3.invalid-access'] = secrets.token_hex(12)
        descriptor = os.open(secret_file, os.O_WRONLY | os.O_TRUNC)
        with os.fdopen(descriptor, 'w') as output_secret:
            json.dump(secret_values, output_secret)
        report['apps'].append(start('s3', missing_bucket, restart=True, access_ref='FILE:storage.s3.invalid-access'))
        alice = client('alice')
        failure_name = prefix + '-write-failure.txt'
        status, error = upload(alice, failure_name, b'this write must fail')
        jobs = [json.loads(line) for line in psql("SELECT payload FROM newplatform.platform_record WHERE kind='file-write-job' AND status_cd='VALID';").splitlines()]
        failed_job = next(item for item in jobs if item['file']['name'] == failure_name)
        check('远端写入失败不暴露文件且保存补偿任务', status == 502 and error.get('code') == 'FILE_STORAGE_FAILED'
              and failed_job['status'] == 'FAILED' and failed_job.get('errorCode') == 'FILE_STORAGE_FAILED'
              and row('file', failed_job['id']) is None and failed_job['file']['storage']['bucket'] == missing_bucket)
        check('默认bucket改变后仍按历史S3引用读取', download(alice, file_a['id'], content_a))

        # seed只模拟对象写成、数据库元数据尚未落地的进程退出窗口，恢复本身由真实新进程执行。
        recovery_ids = {}
        for kind in ('complete', 'missing', 'corrupt'):
            file_id = str(uuid.uuid4())
            body = (prefix + ' recovery ' + kind + '\n').encode()
            frozen = dict(reference, key='acceptance/' + file_id)
            file = dict(stored_a, id=file_id, name=prefix + '-recovery-' + kind + '.txt',
                        size=len(body), sha256=hashlib.sha256(body).hexdigest(), storage=frozen)
            if kind != 'missing':
                written = body if kind == 'complete' else bytes([body[0] ^ 1]) + body[1:]
                assert s3('PUT', bucket, frozen['key'], written)[0] in (200, 204)
            save_row('file-write-job', file_id, {'id': file_id, 'status': 'STAGED', 'file': file}, create=True)
            recovery_ids[kind] = {'id': file_id, 'content': body}
        materializations = APP / 'file-materializations'
        materializations.mkdir(exist_ok=True)
        leftover = materializations / ('s3-' + token + '.read')
        keep = materializations / ('keep-' + token + '.txt')
        leftover.write_text('synthetic interrupted read')
        keep.write_text('must remain')
        persistent_keep = APP / 'files' / (prefix + '-keep')
        persistent_keep.write_text('persistent unrelated to materialization')
        report['apps'].append(start('local', bucket, restart=True))
        alice = client('alice')
        complete = recovery_ids['complete']
        missing, corrupt_case = recovery_ids['missing'], recovery_ids['corrupt']
        check('重启按冻结S3引用恢复STAGED任务', row('file-write-job', complete['id'])['status'] == 'SUCCEEDED'
              and row('file', complete['id']) is not None and download(alice, complete['id'], complete['content']))
        check('重启缺对象任务保持FAILED且无伪成功元数据', row('file-write-job', missing['id'])['status'] == 'FAILED'
              and row('file-write-job', missing['id'])['errorCode'] == 'NO_DATA' and row('file', missing['id']) is None)
        check('重启损坏对象任务保持FAILED且无伪成功元数据', row('file-write-job', corrupt_case['id'])['status'] == 'FAILED'
              and row('file-write-job', corrupt_case['id'])['errorCode'] == 'FILE_INTEGRITY_FAILED' and row('file', corrupt_case['id']) is None)
        check('启动仅回收精确读取残留并保留其他文件', not leftover.exists() and keep.exists() and persistent_keep.exists())
        check('切回local后历史S3与旧local仍可读', download(alice, file_a['id'], content_a)
              and download(alice, local['id'], local_content) and no_reads())
        check('S3持久文件未镜像进local持久files目录', not (APP / 'files' / file_a['id']).exists()
              and not (APP / 'files' / file_b['id']).exists())
        check('验收期间相关源码未变化', report['sourceSha256'] == source_hashes())
        report['created'] = {'local': local['id'], 'aliceS3': file_a['id'], 'bobS3': file_b['id'],
                             'recovery': {key: value['id'] for key, value in recovery_ids.items()}}
        report['exit'] = 0
    except Exception as failure:
        report['exit'] = 1
        report['errorType'] = type(failure).__name__
        report['error'] = str(failure)
        print('STORAGE_ACCEPTANCE_FAILED type=' + type(failure).__name__, flush=True)
    report['commands'] = COMMANDS
    report['passed'] = sum(item['passed'] for item in report['checks'])
    report['failed'] = sum(not item['passed'] for item in report['checks'])
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('STORAGE_ACCEPTANCE_RESULT passed=' + str(report['passed']) + ' failed=' + str(report['failed'])
          + ' exit=' + str(report['exit']) + ' report=' + str(output.relative_to(ROOT)), flush=True)
    return report['exit']


if __name__ == '__main__':
    sys.exit(main())
