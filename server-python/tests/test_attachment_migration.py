from contextlib import contextmanager
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

from service.attachment_migration import (
    ScheduleTicketStore,
    execute_scheduled_attachment,
    start_attachment_migration,
)
from service.local_session import SessionError


class FakeEngine:
    @contextmanager
    def begin(self):
        yield object()


class AttachmentMigrationContract(unittest.TestCase):
    def test_validation_and_collector_report(self):
        admin = {'userId': 'star', 'displayName': 'Star', 'platformAdmin': True, 'orgIds': [], 'apiKeyId': '', 'requestId': 'req-1'}
        emp = {'userId': 'emp', 'displayName': 'Emp', 'platformAdmin': False, 'orgIds': [], 'apiKeyId': '', 'requestId': 'req-2'}

        with self.assertRaises(SessionError) as err:
            start_attachment_migration(FakeEngine(), emp, {'kinds': ['GLOBAL']})
        self.assertEqual((err.exception.status, err.exception.code), (403, 'PERMISSION_DENIED'))

        with self.assertRaises(SessionError) as err:
            start_attachment_migration(FakeEngine(), admin, {'kinds': ['UNKNOWN']})
        self.assertEqual((err.exception.status, err.exception.code), (400, 'VALIDATION_FAILED'))

        with self.assertRaises(SessionError) as err:
            start_attachment_migration(FakeEngine(), admin, {'kinds': ['GLOBAL'], 'limitPerKind': 0})
        self.assertEqual((err.exception.status, err.exception.code), (400, 'VALIDATION_FAILED'))

        with self.assertRaises(SessionError) as err:
            start_attachment_migration(FakeEngine(), admin, {'kinds': ['PROJECT'], 'projectCodes': ['']})
        self.assertEqual((err.exception.status, err.exception.code), (400, 'VALIDATION_FAILED'))

        def fake_collector(kind, _req):
            return [
                {'kind': kind, 'sourceId': 'doc-1', 'jobId': 'job-1', 'unchanged': False},
                {'kind': kind, 'sourceId': 'doc-2', 'jobId': 'job-2', 'unchanged': True},
            ]

        audits = []
        with patch('service.attachment_migration.append_operation_audit', side_effect=lambda _db, _a, action, *_args: audits.append(action)):
            report = start_attachment_migration(FakeEngine(), admin, {'kinds': ['GLOBAL'], 'limitPerKind': 1}, collector=fake_collector)
        self.assertEqual(report['counts'], {'GLOBAL': 1})
        self.assertEqual(len(report['items']), 1)
        self.assertEqual(report['failures'], [])
        self.assertEqual(audits, ['ATTACHMENT_MIGRATION_ACCEPTED', 'ATTACHMENT_MIGRATION_JOB_LINKED'])

    def test_one_time_schedule_ticket_and_replay_rejection(self):
        store = ScheduleTicketStore()
        ticket = store.issue('global-docs', 'trig-1')

        def fake_collector(kind, _req):
            return [{'kind': kind, 'sourceId': 'doc-1', 'jobId': 'job-9', 'unchanged': False}]

        with patch('service.attachment_migration.append_operation_audit'):
            outcome = execute_scheduled_attachment(FakeEngine(), 'global-docs', 'trig-1', ticket, store, collector=fake_collector)
        self.assertTrue(outcome['successful'])
        self.assertIn('processed=1', outcome['summary'])

        with self.assertRaises(SessionError) as replay:
            execute_scheduled_attachment(FakeEngine(), 'global-docs', 'trig-1', ticket, store, collector=fake_collector)
        self.assertEqual((replay.exception.status, replay.exception.code), (403, 'SCHEDULE_TICKET_INVALID'))


if __name__ == '__main__':
    unittest.main()
