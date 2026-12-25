from datetime import datetime, timedelta, timezone
from types import SimpleNamespace
from unittest import TestCase
from unittest.mock import patch

from service.local_session import LocalSessionService, SessionError


class SessionAccessContract(TestCase):
    def setUp(self):
        self.sessions = self.enterContext(patch('service.local_session.Session'))
        self.repository = self.enterContext(patch('service.local_session.IdentityRepository')).return_value
        self.service = LocalSessionService(None, 'disabled')
        self.actor = self.enterContext(patch.object(self.service, 'actor'))
        self.record = SimpleNamespace(user_id='directory-user', expires_at=datetime.now(timezone.utc) + timedelta(minutes=1))
        self.repository.find_session_record.return_value = self.record
        self.repository.session_source_enabled.return_value = True

    def test_authenticated_session_uses_record_owner(self):
        self.assertIs(self.service.access('fixture-token', 'fixture-request'), self.actor.return_value)
        self.actor.assert_called_once_with(self.sessions.return_value.__enter__.return_value,
                                          'fixture-request', user_id='directory-user')

    def test_disabled_source_is_rejected_before_actor_lookup(self):
        self.repository.session_source_enabled.return_value = False
        with self.assertRaises(SessionError) as error:
            self.service.access('fixture-token', 'fixture-request')
        self.assertEqual((error.exception.status, error.exception.code), (401, 'SESSION_EXPIRED'))
        self.actor.assert_not_called()

    def test_expired_session_is_rejected_before_actor_lookup(self):
        self.record.expires_at -= timedelta(minutes=5)
        with self.assertRaises(SessionError) as error:
            self.service.access('fixture-token', 'fixture-request')
        self.assertEqual(error.exception.message, '登录已过期')
        self.actor.assert_not_called()

    def test_service_identity_cannot_use_browser_session(self):
        self.record.user_id = 'api-key:fixture'
        with self.assertRaises(SessionError) as error:
            self.service.access('fixture-token', 'fixture-request')
        self.assertEqual((error.exception.status, error.exception.code), (401, 'API_KEY_INVALID'))
        self.actor.assert_not_called()
