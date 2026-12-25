#!/usr/bin/env python3
"""准备独立 IAM 验收运行目录中的合成服务凭证，不触碰共享运行配置。"""
from pathlib import Path
import json
import os

ROOT = Path(__file__).resolve().parents[3]
RUNTIME = ROOT / 'runtime/fixtures/iam/app'


def main():
    """写入专用 runtime 配置并打印不含凭证值的准备结果。"""
    config = RUNTIME / 'config'
    config.mkdir(parents=True, exist_ok=True)
    secret_file = config / 'secrets.json'
    secret_file.write_text(json.dumps({'credentials': {'iam.fixture.service': 'iam-fixture-service-token'}}, indent=2) + '\n', encoding='utf-8')
    os.chmod(secret_file, 0o600)
    print('IAM_FIXTURE_RUNTIME_PREPARED directory=' + str(RUNTIME) + ' credential_ref=FILE:iam.fixture.service')


if __name__ == '__main__':
    main()
