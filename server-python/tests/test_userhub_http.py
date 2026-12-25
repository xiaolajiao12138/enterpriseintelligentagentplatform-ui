from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from threading import Thread
from time import sleep
from unittest import TestCase

from repository.userhub_http import UserHubHttp
from service.local_session import SessionError


@contextmanager
def http_fixture(handle):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_POST(self):
            self.respond(json.loads(self.rfile.read(int(self.headers['Content-Length']))))

        def do_GET(self):
            self.respond(None)

        def respond(self, query):
            status, body = handle(self.path, query, self.headers)
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(data)))
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
                pass

    with ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
        thread = Thread(target=server.serve_forever)
        thread.start()
        try:
            yield f'http://127.0.0.1:{server.server_port}'
        finally:
            server.shutdown()
            thread.join()


class UserHubProtocol(TestCase):
    def test_json_requests_and_bearer_header(self):
        requests = []

        def handle(path, query, headers):
            requests.append((path, query, headers['Authorization'], headers['Accept'], headers['Content-Type']))
            return 200, {'success': True, 'code': 200, 'total': 1, 'data': [{'userId': 'fixture'}]}

        with http_fixture(handle) as base:
            client = UserHubHttp(base, authentication='bearer', token_provider=lambda: 'fixture-only')
            self.assertEqual(client('userId', 'fixture', 1, 2), (1, [{'userId': 'fixture'}]))
            self.assertEqual(client.departments({'id': 7, 'name': None}), [{'userId': 'fixture'}])
        self.assertEqual(requests, [
            ('/userhub/rest/selectPageQuery', {'userId': 'fixture', 'page': 1, 'size': 2}, 'Bearer fixture-only', 'application/json', 'application/json'),
            ('/userhub/rest/queryDepartment', {'id': 7}, 'Bearer fixture-only', 'application/json', 'application/json'),
        ])

    def test_timeout_is_not_retried(self):
        requests = []

        def handle(path, _query, _headers):
            requests.append(path)
            sleep(0.15)
            return 200, []

        with http_fixture(handle) as base, self.assertRaises(SessionError) as caught:
            UserHubHttp(base, timeout=0.05).departments({'id': 'fixture'})
        self.assertEqual((caught.exception.status, caught.exception.code), (504, 'USERHUB_TIMEOUT'))
        self.assertEqual(len(requests), 1)

    def test_upstream_status_and_bad_envelope(self):
        responses = iter([(503, {}), (200, {'success': True, 'code': 200, 'total': True, 'data': []}), (200, [])])
        with http_fixture(lambda *_: next(responses)) as base:
            client = UserHubHttp(base)
            for expected in ((503, 'USERHUB_HTTP_FAILED'), (502, 'USERHUB_INVALID_RESPONSE')):
                with self.assertRaises(SessionError) as caught:
                    client('userName', 'fixture', 1, 2)
                self.assertEqual((caught.exception.status, caught.exception.code), expected)
            self.assertEqual(client.departments({'id': 'fixture'}), [])
