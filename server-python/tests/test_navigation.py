import unittest

from service.navigation import navigation_for


class NavigationContract(unittest.TestCase):
    def setUp(self):
        self.actor = {
            'userId': 'employee', 'displayName': 'Employee', 'orgIds': ['dept'],
            'roles': [], 'capabilities': [], 'platformAdmin': False,
            'roleNames': {}, 'apiKeyId': '', 'requestId': '',
        }

    def test_employee_without_grants_can_see_knowledge(self):
        result = navigation_for(self.actor)
        self.assertEqual(result['menuIds'], ['knowledge'])
        self.assertEqual(len(result['catalog']), 16)
        self.assertNotIn('auth-integrations', [item['id'] for item in result['catalog']])

    def test_effective_grants_and_owned_types_are_returned_in_catalog_order(self):
        result = navigation_for(self.actor, ['personal', 'bogus', 'workbench'],
                                ['WORKFLOW', 'CUSTOM', 'AGENT'])
        self.assertEqual(result['menuIds'],
                         ['workbench', 'agents', 'resources', 'knowledge', 'workflows', 'personal'])

    def test_resource_creator_does_not_receive_management_menus(self):
        self.actor['capabilities'] = ['RESOURCE_CREATE']
        self.assertEqual(navigation_for(self.actor)['menuIds'],
                         ['agents', 'resources', 'models', 'knowledge', 'graphs', 'workflows'])

    def test_admin_has_all_menus_including_auth_integrations(self):
        self.actor['platformAdmin'] = True
        result = navigation_for(self.actor)
        self.assertEqual(result['menuIds'], [
            'workbench', 'agents', 'files', 'resources', 'models', 'knowledge',
            'graphs', 'workflows', 'schedules', 'resource-bundles', 'roles',
            'organization', 'api-keys', 'api-key-audits', 'operations', 'personal',
            'auth-integrations',
        ])

    def test_api_key_identity_never_gets_employee_or_admin_menus(self):
        self.actor.update(userId='api-key:fixture', platformAdmin=True)
        result = navigation_for(self.actor)
        self.assertEqual(result['menuIds'], [])
        self.assertEqual(len(result['catalog']), 16)

class NavigationHttpContract(unittest.TestCase):
    def setUp(self):
        from types import SimpleNamespace
        from unittest.mock import MagicMock

        from fastapi import FastAPI
        from fastapi.testclient import TestClient

        from controller.local_session import session_routes
        from controller.request_ids import request_ids
        from service.local_session import SessionError

        self.actor = {'userId': 'employee', 'orgIds': ['dept'],
                      'platformAdmin': False, 'capabilities': []}
        self.session = MagicMock()
        self.session.access.side_effect = self._authorize
        self.error = SessionError(401, 'UNAUTHENTICATED', 'Login required')
        self.execute = self.session.engine.connect.return_value.__enter__.return_value.execute
        self.execute.return_value.one.return_value = SimpleNamespace(
            menu_ids=['files', 'bogus'], owned_types=['AGENT'])

        app = FastAPI()
        app.middleware('http')(request_ids)
        app.include_router(session_routes(self.session))
        self.http = self.enterContext(TestClient(app))

    def _authorize(self, token, request_id, logout=False):
        if token != 'fixture':
            raise self.error
        return self.actor

    def test_authenticated_navigation_uses_scoped_database_result(self):
        response = self.http.get('/api/navigation', headers={'Authorization': 'Bearer fixture'})
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()['menuIds'], ['agents', 'files', 'knowledge'])
        self.assertEqual(self.execute.call_args.args[1],
                         {'user_id': 'employee', 'org_ids': ['dept']})
        self.assertEqual(self.execute.call_count, 1)

    def test_unauthenticated_navigation_is_rejected_before_database_read(self):
        response = self.http.get('/api/navigation')
        self.assertEqual(response.status_code, 401)
        self.assertEqual(response.json()['code'], 'UNAUTHENTICATED')
        self.execute.assert_not_called()

