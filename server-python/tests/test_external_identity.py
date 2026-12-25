from datetime import datetime, timedelta, timezone
from unittest import TestCase

from service.external_identity import parse_verified_ticket
from service.local_session import SessionError


class TicketResultContract(TestCase):
    def setUp(self):
        self.now = datetime(2026, 12, 3, tzinfo=timezone.utc)
        self.result = {'schemaVersion': '1', 'valid': True, 'verifiedAt': self.now.isoformat(),
                       'expiresAt': (self.now + timedelta(minutes=1)).isoformat(),
                       'subject': {'id': 'fixture-subject', 'loginName': 'fixture', 'displayName': '合成用户', 'enabled': True},
                       'organizationPaths': [{'primary': True, 'currentOrgId': 'child', 'path': [
                           {'id': 'root', 'parentId': '0', 'name': '根', 'enabled': True},
                           {'id': 'child', 'parentId': 'root', 'name': '部门', 'enabled': True},
                       ]}]}

    def test_accepts_complete_chain(self):
        identity = parse_verified_ticket(self.result, now=self.now)
        self.assertEqual(identity.subject.identifier, 'fixture-subject')
        self.assertEqual([node.identifier for node in identity.paths[0].nodes], ['root', 'child'])

    def test_rejects_expired_result(self):
        with self.assertRaises(SessionError) as caught:
            parse_verified_ticket(self.result, now=self.now + timedelta(minutes=1))
        self.assertEqual((caught.exception.status, caught.exception.code), (401, 'AUTH_TICKET_INVALID'))

    def test_rejects_broken_chain(self):
        self.result['organizationPaths'][0]['path'][1]['parentId'] = 'unrelated'
        with self.assertRaises(SessionError) as caught:
            parse_verified_ticket(self.result, now=self.now)
        self.assertEqual((caught.exception.status, caught.exception.code), (502, 'AUTH_ORGANIZATION_INVALID'))

    def test_rejects_disabled_user(self):
        self.result['subject']['enabled'] = False
        with self.assertRaises(SessionError) as caught:
            parse_verified_ticket(self.result, now=self.now)
        self.assertEqual((caught.exception.status, caught.exception.code), (403, 'AUTH_USER_DISABLED'))
