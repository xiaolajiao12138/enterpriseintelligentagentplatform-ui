from datetime import datetime, timedelta, timezone
from hashlib import md5
from unittest import TestCase

from repository.investment_auth import InvestmentAuth
from service.local_session import SessionError
from test_userhub_http import http_fixture


class InvestmentProtocol(TestCase):
    def test_signed_ticket_and_cookie_use_distinct_protocols(self):
        requests = []
        subject = {'id': 'subject', 'loginName': 'fixture', 'displayName': '合成员工'}
        root = {'id': 'root', 'parentId': '0', 'name': '根'}
        child = {'id': 'child', 'parentId': 'root', 'name': '下级'}

        def handle(path, body, headers):
            requests.append((path, body, headers.get('Cookie')))
            stamp = headers['timestamp']
            assert headers['ak'] == 'fixture-ak' and headers['signature'] == md5(('fixture-akfixture-sk' + stamp).encode()).hexdigest()
            assert headers['X-Request-Id'] == 'fixture-request' and headers['X-Protocol-Version'] == '1'
            if path.endswith('/getTokenCode'):
                return 200, {'code': 200, 'data': {'subject': subject, 'organizationPaths': [{'path': [child, root]}]}}
            now = datetime.now(timezone.utc)
            return 200, {'schemaVersion': '1', 'valid': True, 'subject': {**subject, 'enabled': True},
                         'verifiedAt': now.isoformat(), 'expiresAt': (now + timedelta(minutes=1)).isoformat(),
                         'organizationPaths': [{'primary': True, 'currentOrgId': 'child',
                                                'path': [{**item, 'enabled': True} for item in (root, child)]}]}

        with http_fixture(handle) as base:
            adapter = InvestmentAuth(base, lambda: ('fixture-ak', 'fixture-sk'))
            config = {'code': 'investment', 'entry': 'investment', 'timeout_seconds': 3}
            self.assertEqual(adapter({**config, 'verify_url': base + '/ticket'}, 'fixture-request', 'test-ticket').subject.identifier, 'subject')
            identity = adapter({**config, 'verify_url': base + '/rest/getTokenCode'}, 'fixture-request', 'NP_SESSION=omit; upstream=fixture')
            self.assertIsNone(identity.expires_at)
            self.assertEqual(identity.subject.identifier, 'fixture')
            self.assertEqual([node.identifier for node in identity.paths[0].nodes], ['root', 'child'])
            with self.assertRaises(SessionError) as caught:
                adapter({**config, 'verify_url': base.replace('127.0.0.1', 'localhost') + '/ticket'}, 'fixture-request', 'test-ticket')
            self.assertEqual(caught.exception.code, 'AUTH_VERIFY_URL_INVALID')
        self.assertEqual(len(requests), 2)
        self.assertEqual(requests[0][1]['ticket'], 'test-ticket')
        self.assertEqual(requests[0][1]['audience'], 'agent-platform')
        self.assertEqual(requests[0][1]['entryCode'], 'investment')
        self.assertEqual(requests[1], ('/rest/getTokenCode', None, 'upstream=fixture'))
