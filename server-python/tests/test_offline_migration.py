from contextlib import contextmanager
import unittest

from service.offline_migration import import_legacy_snapshot


class _Result:
    def __init__(self, rowcount):
        self.rowcount = rowcount


class _FakeConn:
    def __init__(self, seen):
        self.seen = seen

    def execute(self, stmt, params):
        sql = str(stmt)
        key = (sql.split('INTO ')[1].split()[0], params['id'])
        if key in self.seen:
            return _Result(0)
        self.seen.add(key)
        return _Result(1)


class _FakeEngine:
    def __init__(self):
        self.seen = set()

    @contextmanager
    def begin(self):
        yield _FakeConn(self.seen)


class OfflineMigrationContract(unittest.TestCase):
    def test_idempotent_snapshot_import(self):
        engine = _FakeEngine()
        snapshot = {
            'orgs': [{'id': 'legacy-org-1', 'name': '合成历史组织'}],
            'users': [{'id': 'legacy-user-1', 'displayName': '合成历史用户'}],
            'roles': [{'id': 'legacy-role-1', 'name': '合成历史角色'}],
        }
        first = import_legacy_snapshot(engine, snapshot)
        second = import_legacy_snapshot(engine, snapshot)
        self.assertEqual(first, {'orgs': 1, 'users': 1, 'roles': 1})
        self.assertEqual(second, {'orgs': 0, 'users': 0, 'roles': 0})


if __name__ == '__main__':
    unittest.main()
