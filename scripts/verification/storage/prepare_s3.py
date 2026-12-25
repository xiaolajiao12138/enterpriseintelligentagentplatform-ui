#!/usr/bin/env python3
"""下载官方SeaweedFS并准备真实S3兼容验收；只操作本任务目录、凭证和独立容器。"""
from pathlib import Path
import hashlib
import json
import os
import secrets
import subprocess
import tarfile
import time
import urllib.request

ROOT = Path(__file__).resolve().parents[3]
CACHE = ROOT / '.cache/storage-seaweed'
DATA = ROOT / 'runtime/storage-seaweed'
APP = ROOT / 'runtime/storage-app'
EVIDENCE = ROOT / 'evidence/acceptance/storage'
RELEASE = '4.48'


def private_json(path, value):
    """独占创建0600秘密文件，已有文件不覆盖且不输出内容。"""
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as output:
        json.dump(value, output)


def main():
    """二进制落在.cache/storage-*，数据和凭证只落runtime/storage-*，不触碰现有Docker服务。"""
    for directory in (CACHE, DATA, APP / 'config', EVIDENCE):
        directory.mkdir(parents=True, exist_ok=True)
    binary = CACHE / 'weed'
    provenance = EVIDENCE / 's3-binary.json'
    if not binary.exists():
        headers = {'User-Agent': 'newplatform-storage-verification'}
        with urllib.request.urlopen(urllib.request.Request('https://api.github.com/repos/seaweedfs/seaweedfs/releases/tags/'
                                      + RELEASE, headers=headers), timeout=30) as response:
            release = json.load(response)
        asset = next(item for item in release['assets'] if item['name'] == 'linux_arm64.tar.gz')
        archive = CACHE / 'linux_arm64.tar.gz'
        if not archive.exists():
            # release资产API通过GitHub官方CDN返回二进制，避免直链在当前网络中超时。
            request = urllib.request.Request(asset['url'] + '?storage_download=' + str(int(time.time())),
                                             headers={**headers, 'Accept': 'application/octet-stream'})
            with urllib.request.urlopen(request, timeout=60) as response, archive.open('wb') as output:
                while block := response.read(1024 * 1024):
                    output.write(block)
        digest = hashlib.sha256(archive.read_bytes()).hexdigest()
        if asset.get('digest'):
            assert asset['digest'] == 'sha256:' + digest, '官方release摘要不匹配'
        with tarfile.open(archive) as contents:
            member = next(item for item in contents if item.name.lstrip('./') == 'weed' and item.isfile())
            with contents.extractfile(member) as source, binary.open('wb') as output:
                while block := source.read(1024 * 1024):
                    output.write(block)
        binary.chmod(0o755)
        provenance.write_text(json.dumps({'source': asset['browser_download_url'], 'assetId': asset['id'],
            'release': RELEASE, 'archiveSha256': digest, 'officialDigest': asset.get('digest'),
            'binarySha256': hashlib.sha256(binary.read_bytes()).hexdigest(), 'architecture': 'linux-arm64',
            'boundary': '真实SeaweedFS S3兼容服务，非协议fixture；MinIO官方archive HTTP410，quay匿名manifest401'}, indent=2) + '\n')
    configuration = DATA / 's3.json'
    secret_path = APP / 'config/secrets.json'
    if not configuration.exists():
        access, secret = secrets.token_hex(12), secrets.token_hex(24)
        private_json(configuration, {'identities': [{'name': 'newplatform-storage-only',
            'credentials': [{'accessKey': access, 'secretKey': secret}], 'actions': ['Admin', 'Read', 'Write', 'List', 'Tagging']}]})
        private_json(secret_path, {'storage.s3.access': access, 'storage.s3.secret': secret})
    command = ['docker', 'run', '--detach', '--name', 'newplatform-storage-s3',
        '--publish', '127.0.0.1:19130:8333',
        '--mount', 'type=bind,src=' + str(binary) + ',dst=/usr/local/bin/weed,readonly',
        '--mount', 'type=bind,src=' + str(DATA) + ',dst=/data',
        'ubuntu:24.04', '/usr/local/bin/weed', 'server', '-dir=/data', '-s3', '-s3.port=8333',
        '-s3.config=/data/s3.json', '-ip=127.0.0.1', '-ip.bind=0.0.0.0', '-master.volumeSizeLimitMB=100', '-volume.max=64']
    result = subprocess.run(command, capture_output=True, text=True)
    (EVIDENCE / 's3-start.json').write_text(json.dumps({'command': command, 'exit': result.returncode}, indent=2) + '\n')
    if result.returncode:
        raise RuntimeError('独立S3容器启动失败，未覆盖或停止已有容器')
    # 容器创建成功还不等于S3可用；等待真实签名写读通过，不用固定sleep猜测ready。
    from common import s3
    for _ in range(60):
        try:
            status, _ = s3('PUT', 'newplatform-storage-readiness')
            if status in (200, 204, 409) and s3('PUT', 'newplatform-storage-readiness', 'ready', b'ready')[0] in (200, 204) \
                    and s3('GET', 'newplatform-storage-readiness', 'ready') == (200, b'ready'):
                break
        except Exception:
            pass
        time.sleep(1)
    else:
        raise RuntimeError('独立S3真实签名写读未就绪')
    print('STORAGE_REAL_S3_STARTED provider=SeaweedFS release=' + RELEASE + ' port=19130')


if __name__ == '__main__':
    main()
