"""Verify the public startup contract against a running development backend."""

import argparse
import json
import unittest
from urllib.request import urlopen
from uuid import UUID


class PublicContract(unittest.TestCase):
    def read_json(self, path):
        with urlopen(self.base_url + path, timeout=5) as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(response.headers.get_content_type(), 'application/json')
            trace_id = UUID(response.headers['X-Trace-Id'])
            request_id = UUID(response.headers['X-Request-Id'])
            self.assertEqual((trace_id.version, request_id.version), (4, 4))
            self.assertNotEqual(trace_id, request_id)
            return json.load(response)

    def test_health(self):
        self.assertEqual(self.read_json('/api/health'), {
            'status': 'UP', 'application': 'newplatform',
            'schema': self.schema, 'identityMode': self.mode,
        })

    def test_login_mode(self):
        self.assertEqual(self.read_json('/api/auth/mode'), {
            'mode': self.mode, 'users': [],
        })


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url', default='http://127.0.0.1:18081')
    parser.add_argument('--mode', choices=('simulated', 'disabled'), default='simulated')
    parser.add_argument('--schema', default='newplatform')
    args = parser.parse_args()
    PublicContract.base_url = args.base_url.rstrip('/')
    PublicContract.mode = args.mode
    PublicContract.schema = args.schema
    unittest.main(argv=[__file__], verbosity=2)
