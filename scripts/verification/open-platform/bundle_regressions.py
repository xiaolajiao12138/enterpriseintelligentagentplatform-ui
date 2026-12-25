#!/usr/bin/env python3
"""真实PG9.2.4与HTTP回归资源包编辑范围、坏引用清理和并发版本；仅新增隔离验收身份。"""
import concurrent.futures
import datetime as dt
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import uuid
sys.dont_write_bytecode = True
from acceptance_api import Client

ROOT = Path(__file__).resolve().parents[3]
TAG = uuid.uuid4().hex[:8]
CHECKS = []


def check(name, condition):
    if not condition:
        raise AssertionError(name)
    CHECKS.append({'name': name, 'status': 'PASS'})
    print('PASS', name, flush=True)


def seed_allocator():
    """通过psql参数引用安全插入唯一验收用户，明确限定newplatform表，不修改既有人。"""
    user_id = 'bundle-review-' + TAG
    payload = {'id': user_id, 'name': '资源包审查回归-' + TAG, 'orgIds': ['company-a'], 'roles': ['ALLOCATOR', 'USER'], 'enabled': True}
    command = ['docker', 'exec', '-i', 'newplatform-pg924', 'psql', '-U', 'postgres', '-d', 'postgres', '-X', '-v', 'ON_ERROR_STOP=1', '-v', 'uid=' + user_id, '-v', 'payload=' + json.dumps(payload), '-f', '-']
    sql = "DO $verify$ BEGIN IF current_setting('server_version_num') <> '90204' THEN RAISE EXCEPTION 'Exact PostgreSQL 9.2.4 required'; END IF; END $verify$;\nPREPARE seed_bundle_user(text,text) AS INSERT INTO newplatform.platform_record(kind,id,owner_id,resource_id,payload) VALUES ('user',$1,$1,NULL,$2);\nEXECUTE seed_bundle_user(:'uid',:'payload');\n"
    result = subprocess.run(command, input=sql, text=True, capture_output=True)
    if result.returncode:
        raise AssertionError('seed-allocator-postgresql-exit-' + str(result.returncode))
    return user_id


def main():
    admin = Client('http://127.0.0.1:18080', 'admin')
    actor_id = seed_allocator()
    allocator = Client('http://127.0.0.1:18080', actor_id)
    report = {'tag': TAG, 'cwd': str(ROOT), 'command': '/usr/bin/python3 scripts/verification/open-platform/bundle_regressions.py', 'actorId': actor_id, 'created': []}
    keys = []
    def resource():
        row = admin.json('POST', '/resources', {'type': 'SKILL', 'name': '资源包回归-' + TAG, 'ownerOrgId': 'group', 'config': {}, 'bindings': []})
        report['created'].append({'kind': 'resource', 'id': row['id']})
        return row['id']
    def bundle(ids, client=admin):
        row = client.json('POST', '/resource-bundles', {'name': '资源包回归-' + TAG, 'resourceIds': ids})
        report['created'].append({'kind': 'bundle', 'id': row['id']})
        return row
    def grant(resource_id, actions):
        return admin.json('POST', '/resource-grants', {'resourceId': resource_id, 'subjectType': 'USER', 'subjectId': actor_id, 'actions': actions})
    try:
        first, added = resource(), resource()
        grant(first, ['USE', 'ASSIGN']); grant(added, ['USE', 'ASSIGN'])
        pack = bundle([first])
        admin.json('POST', '/resource-bundle-grants', {'bundleId': pack['id'], 'subjectType': 'ORG', 'subjectId': 'company-b', 'actions': ['USE']})
        response = allocator.json('PUT', '/resource-bundles/' + pack['id'], {**pack, 'resourceIds': [first, added]}, expected=403)
        check('P1-cross-org-member-addition-rejected', response.get('code') == 'PERMISSION_DENIED')
        unchanged = next(b for b in admin.json('GET', '/resource-bundles') if b['id'] == pack['id'])
        check('P1-denied-edit-preserves-members-and-version', unchanged['resourceIds'] == [first] and unchanged['recordVersion'] == pack['recordVersion'])
        empty = bundle([])
        allocator.json('PUT', '/resource-bundles/' + empty['id'], {**empty, 'resourceIds': [added]}, expected=403)
        check('empty-package-cannot-be-taken-over', True)
        own_empty = bundle([], allocator)
        own_empty = allocator.json('PUT', '/resource-bundles/' + own_empty['id'], {**own_empty, 'resourceIds': [added]})
        check('own-empty-package-remains-editable', own_empty['resourceIds'] == [added])
        key_pack = bundle([first])
        key = admin.json('POST', '/api-keys', {'name': '跨组织Key-' + TAG, 'ownerOrgId': 'company-b', 'bundleIds': [key_pack['id']], 'enabled': False})
        keys.append(key['id']); key.pop('secret', None)
        allocator.json('PUT', '/resource-bundles/' + key_pack['id'], {**key_pack, 'resourceIds': [first, added]}, expected=403)
        check('disabled-cross-org-key-member-expansion-rejected', True)
        assign_only = resource(); grant(assign_only, ['ASSIGN'])
        admin.json('PUT', '/api-keys/' + key['id'], {'ownerOrgId': 'company-a'})
        allocator.json('PUT', '/resource-bundles/' + key_pack['id'], {**key_pack, 'resourceIds': [first, assign_only]}, expected=403)
        check('ASSIGN-only-cannot-confer-Key-USE', True)
        dead = resource(); stale = bundle([dead, first])
        stale_grant = admin.json('POST', '/resource-bundle-grants', {'bundleId': stale['id'], 'subjectType': 'USER', 'subjectId': 'alice', 'actions': ['USE']})
        admin.json('DELETE', '/resources/' + dead)
        listed = next(b for b in admin.json('GET', '/resource-bundles') if b['id'] == stale['id'])
        check('P2-admin-sees-package-with-deleted-resource', dead in listed.get('unavailableResourceIds', []))
        check('P2-grants-readable-despite-deleted-member', any(g['id'] == stale_grant['id'] for g in admin.json('GET', '/resource-bundle-grants?bundleId=' + stale['id'])))
        admin.json('DELETE', '/resource-bundle-grants/' + stale_grant['id'])
        check('P2-grant-can-be-revoked-despite-deleted-member', True)
        cleaned = admin.json('PUT', '/resource-bundles/' + stale['id'], {**listed, 'resourceIds': [first]})
        check('P2-deleted-resource-can-be-removed', cleaned['resourceIds'] == [first] and not cleaned.get('unavailableResourceIds'))
        all_dead = bundle([first]); admin.json('DELETE', '/resources/' + first)
        admin.json('DELETE', '/resource-bundles/' + all_dead['id'])
        check('P2-all-deleted-package-can-be-deleted', all_dead['id'] not in {b['id'] for b in admin.json('GET', '/resource-bundles')})
        concurrent_pack = bundle([added])
        def update(index):
            client = Client('http://127.0.0.1:18080', 'admin')
            return client.call('PUT', '/resource-bundles/' + concurrent_pack['id'], {**concurrent_pack, 'description': 'parallel-' + str(index)}, expected=(200, 409))[1]
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            statuses = list(pool.map(update, [1, 2]))
        check('parallel-stale-version-one-winner-one-conflict', sorted(statuses) == [200, 409])
        report['exitCode'] = 0
    except Exception as error:
        report['exitCode'] = 1
        report['failure'] = {'type': type(error).__name__, 'message': str(error)}
        print('BUNDLE_REGRESSION_FAILED', str(error), flush=True)
    finally:
        for key_id in keys:
            admin.json('DELETE', '/api-keys/' + key_id)
        admin.json('PUT', '/identity/users/' + actor_id, {'enabled': False})
        report['checks'] = CHECKS; report['passed'] = len(CHECKS)
        report['runtimeJarSha256'] = hashlib.sha256((ROOT / 'runtime/app/newplatform-server-1.0.0.jar').read_bytes()).hexdigest()
        report['finishedAt'] = dt.datetime.now(dt.timezone.utc).isoformat()
        output = ROOT / 'evidence/open-platform/api'; output.mkdir(parents=True, exist_ok=True)
        (output / f'bundle-regression-{TAG}.json').write_text(json.dumps(report, indent=2, ensure_ascii=False))
        (output / 'bundle-regression-latest.json').write_text(json.dumps(report, indent=2, ensure_ascii=False))
        print('BUNDLE_REGRESSION_' + ('PASSED' if report['exitCode'] == 0 else 'FAILED'), len(CHECKS), flush=True)
    return report['exitCode']


if __name__ == '__main__':
    sys.exit(main())
