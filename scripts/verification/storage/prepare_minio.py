#!/usr/bin/env python3
"""从MinIO官方容器仓库提取arm64二进制，只用现有Ubuntu镜像启动独立S3验收实例。"""
from pathlib import Path
import hashlib
import json
import os
import secrets
import subprocess
import tarfile
import urllib.request

ROOT = Path(__file__).resolve().parents[3]
CACHE = ROOT / '.cache/storage-minio'
DATA = ROOT / 'runtime/storage-minio'
APP = ROOT / 'runtime/storage-app'
EVIDENCE = ROOT / 'evidence/acceptance/storage'
REGISTRY = 'https://quay.io/v2/minio/minio'
TAG = 'RELEASE.2025-04-22T22-12-26Z'


def fetch(url, token=None, accept=None):
    """匿名仓库bearer只留在内存，不写文件或日志。"""
    headers = {}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    if accept:
        headers['Accept'] = accept
    return urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=60)


def main():
    """固定挂载当前任务目录和19130端口；已有同名容器不覆盖，凭证文件只允许当前用户访问。"""
    for directory in (CACHE, DATA, APP / 'config', EVIDENCE):
        directory.mkdir(parents=True, exist_ok=True)
    binary = CACHE / 'minio'
    provenance = EVIDENCE / 'minio-binary.json'
    if not binary.exists():
        with fetch('https://quay.io/v2/auth?service=quay.io&scope=repository:minio/minio:pull') as response:
            token = json.load(response)['token']
        accept = ','.join(('application/vnd.docker.distribution.manifest.list.v2+json',
                           'application/vnd.docker.distribution.manifest.v2+json',
                           'application/vnd.oci.image.index.v1+json', 'application/vnd.oci.image.manifest.v1+json'))
        with fetch(REGISTRY + '/manifests/' + TAG, token, accept) as response:
            manifest = json.load(response)
        if 'manifests' in manifest:
            selected = next(item for item in manifest['manifests']
                            if item['platform']['architecture'] == 'arm64' and item['platform']['os'] == 'linux')
            with fetch(REGISTRY + '/manifests/' + selected['digest'], token, accept) as response:
                manifest = json.load(response)
        for index, layer in enumerate(manifest['layers']):
            archive = CACHE / ('layer-' + str(index) + '.tar.gz')
            if not archive.exists():
                with fetch(REGISTRY + '/blobs/' + layer['digest'], token) as response, archive.open('wb') as output:
                    while block := response.read(1024 * 1024):
                        output.write(block)
            assert hashlib.sha256(archive.read_bytes()).hexdigest() == layer['digest'].split(':')[1], '镜像层SHA256不匹配'
            with tarfile.open(archive) as contents:
                member = next((item for item in contents if item.name.lstrip('./') == 'usr/bin/minio' and item.isfile()), None)
                if member:
                    with contents.extractfile(member) as source, binary.open('wb') as output:
                        while block := source.read(1024 * 1024):
                            output.write(block)
                    binary.chmod(0o755)
                    provenance.write_text(json.dumps({'registry': REGISTRY, 'tag': TAG, 'layerDigest': layer['digest'],
                        'binarySha256': hashlib.sha256(binary.read_bytes()).hexdigest(), 'architecture': 'linux-arm64',
                        'boundary': '真实MinIO，官方quay.io镜像层提取二进制；未运行额外镜像'}, indent=2) + '\n')
                    break
        assert binary.exists(), '官方镜像层未找到MinIO二进制'
    environment = CACHE / 'minio.env'
    secret_path = APP / 'config/secrets.json'
    if not environment.exists():
        access, secret = secrets.token_hex(12), secrets.token_hex(24)
        descriptor = os.open(environment, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, 'w') as output:
            output.write('MINIO_ROOT_USER=' + access + '\nMINIO_ROOT_PASSWORD=' + secret + '\nMINIO_BROWSER=off\n')
        descriptor = os.open(secret_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, 'w') as output:
            json.dump({'storage.s3.access': access, 'storage.s3.secret': secret}, output)
    result = subprocess.run(['docker', 'run', '--detach', '--name', 'newplatform-storage-minio',
        '--publish', '127.0.0.1:19130:9000', '--env-file', str(environment),
        '--mount', 'type=bind,src=' + str(binary) + ',dst=/usr/local/bin/minio,readonly',
        '--mount', 'type=bind,src=' + str(DATA) + ',dst=/data',
        'ubuntu:24.04', '/usr/local/bin/minio', 'server', '/data', '--address', ':9000'],
        capture_output=True, text=True)
    (EVIDENCE / 'minio-start.json').write_text(json.dumps({'command': ['docker', 'run', '--detach', '--name',
        'newplatform-storage-minio', '--publish', '127.0.0.1:19130:9000', '--env-file', str(environment),
        '--mount', 'type=bind,src=' + str(binary) + ',dst=/usr/local/bin/minio,readonly',
        '--mount', 'type=bind,src=' + str(DATA) + ',dst=/data', 'ubuntu:24.04', '/usr/local/bin/minio', 'server',
        '/data', '--address', ':9000'], 'exit': result.returncode}, indent=2) + '\n')
    if result.returncode:
        raise RuntimeError('独立MinIO容器启动失败，未覆盖或停止已有容器')
    print('STORAGE_REAL_MINIO_STARTED port=19130 binarySha256=' + hashlib.sha256(binary.read_bytes()).hexdigest())


if __name__ == '__main__':
    main()
