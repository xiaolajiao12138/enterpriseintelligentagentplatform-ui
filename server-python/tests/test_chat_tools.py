import asyncio
from contextlib import contextmanager
import unittest
from unittest.mock import patch

from service.local_session import SessionError
from service.text_chat import TextChat, fixed_calculation_tool, knowledge_search_tool


class FakeEngine:
    @contextmanager
    def connect(self):
        yield object()

    @contextmanager
    def begin(self):
        yield object()


class ChatTwoStepToolsContract(unittest.TestCase):
    def _run_chat(self, model, tools, *, max_tool_rounds=4, allow_kb=True):
        engine = FakeEngine()
        chat = TextChat(engine, model, tools=tools, max_tool_rounds=max_tool_rounds)
        actor = {
            'userId': 'emp-1',
            'displayName': '员工甲',
            'platformAdmin': False,
            'orgIds': ['org-1'],
            'apiKeyId': '',
            'requestId': 'req-tool-1',
        }
        events = []
        messages = [{'role': 'user', 'content': '请计算50MW光伏4小时发电量并检索光伏巡检规范'}]
        run_state = {'status': 'QUEUED'}

        def fake_run_change(_engine, _actor, _run, kind, payload=None, **_kwargs):
            payload = dict(payload or {})
            events.append((kind, payload))
            if kind == 'run.started':
                run_state['status'] = 'RUNNING'
            elif kind in ('run.completed', 'run.failed', 'run.cancelled', 'run.interrupted'):
                run_state['status'] = payload['status']
                run_state['code'] = payload.get('code', '')
                run_state['result'] = payload.get('result', {})
                if kind == 'run.completed':
                    messages.append({'role': 'assistant', 'content': payload['result'].get('text', '')})
            return {'status': run_state['status']}

        def fake_require(_db, _resource, _actor, resource_id, action):
            if not allow_kb and resource_id == 'kb-1' and action == 'USE':
                raise SessionError(403, 'PERMISSION_DENIED', '无权使用该知识库')

        def fake_directory_row(_db, resource_id):
            if resource_id == 'kb-1':
                return {'id': 'kb-1', 'resource_type': 'KNOWLEDGE', 'published_revision_id': 'rev-kb-1'}
            return {'id': resource_id, 'resource_type': 'MODEL', 'published_revision_id': 'rev-model-1'}

        with patch('service.text_chat.run_change', side_effect=fake_run_change), \
             patch('service.text_chat.directory_row', side_effect=fake_directory_row), \
             patch('service.text_chat.require', side_effect=fake_require), \
             patch.object(chat, 'require_current_model', return_value=None):
            asyncio.run(chat.execute(
                actor,
                'run-1',
                {'model': 'mock-chat', 'capabilities': ['CHAT']},
                messages[0]['content'],
                [],
                'MODEL',
                'rev-model-1',
            ))
        return events, messages, run_state

    def test_two_step_readonly_tools_stream_and_history(self):
        def fake_search(_engine, _actor, space_id, body):
            self.assertEqual(space_id, 'kb-1')
            self.assertEqual(body['query'], '光伏巡检规范')
            return {
                'items': [
                    {'documentId': 'doc-1', 'content': '深圳能源光伏巡检规范：发电量超100MWh须每日复核逆变器。', 'score': 0.95}
                ]
            }

        async def mock_model(_config, _message, history):
            tool_steps = [item for item in history if item.get('role') == 'tool']
            if len(tool_steps) == 0:
                yield {
                    'type': 'tool_call',
                    'name': 'power_output_calc',
                    'arguments': {'capacityMw': 50, 'hours': 4, 'efficiency': 0.8},
                }
                return
            if len(tool_steps) == 1:
                self.assertEqual(tool_steps[0]['result']['outputMwh'], 160.0)
                yield {
                    'type': 'tool_call',
                    'name': 'knowledge_search',
                    'arguments': {'knowledgeSpaceId': 'kb-1', 'query': '光伏巡检规范', 'topK': 3},
                }
                return
            calc = tool_steps[0]['result']['outputMwh']
            snippet = tool_steps[1]['result']['items'][0]['content']
            yield f'计算发电量为{calc}MWh；'
            yield f'依据知识库：{snippet}'

        tools = {
            'power_output_calc': fixed_calculation_tool(),
            'knowledge_search': knowledge_search_tool(fake_search),
        }
        events, messages, run_state = self._run_chat(mock_model, tools)

        self.assertEqual(
            [kind for kind, _ in events],
            [
                'run.started',
                'tool.started',
                'tool.completed',
                'tool.started',
                'tool.completed',
                'message.started',
                'message.delta',
                'message.delta',
                'message.completed',
                'run.completed',
            ],
        )
        self.assertEqual(events[1][1]['toolName'], 'power_output_calc')
        self.assertEqual(events[2][1]['result']['outputMwh'], 160.0)
        self.assertEqual(events[3][1]['toolName'], 'knowledge_search')
        self.assertEqual(run_state['status'], 'COMPLETED')
        expected_reply = '计算发电量为160.0MWh；依据知识库：深圳能源光伏巡检规范：发电量超100MWh须每日复核逆变器。'
        self.assertEqual(run_state['result']['text'], expected_reply)
        self.assertEqual(messages[-1], {'role': 'assistant', 'content': expected_reply})

    def test_knowledge_tool_permission_denied(self):
        async def mock_model(_config, _message, _history):
            yield {
                'type': 'tool_call',
                'name': 'knowledge_search',
                'arguments': {'knowledgeSpaceId': 'kb-1', 'query': '光伏巡检规范'},
            }

        tools = {'knowledge_search': knowledge_search_tool(lambda *_a: {'items': []})}
        _events, messages, run_state = self._run_chat(mock_model, tools, allow_kb=False)
        self.assertEqual(run_state['status'], 'FAILED')
        self.assertEqual(run_state['code'], 'PERMISSION_DENIED')
        self.assertEqual(len(messages), 1)

    def test_tool_arguments_validation_rejected(self):
        async def mock_model(_config, _message, _history):
            yield {
                'type': 'tool_call',
                'name': 'power_output_calc',
                'arguments': {'capacityMw': -5, 'hours': 4},
            }

        tools = {'power_output_calc': fixed_calculation_tool()}
        _events, _messages, run_state = self._run_chat(mock_model, tools)
        self.assertEqual(run_state['status'], 'FAILED')
        self.assertEqual(run_state['code'], 'TOOL_ARGUMENTS_INVALID')

    def test_tool_max_rounds_exceeded(self):
        async def mock_model(_config, _message, _history):
            yield {
                'type': 'tool_call',
                'name': 'power_output_calc',
                'arguments': {'capacityMw': 10, 'hours': 2, 'efficiency': 0.9},
            }

        tools = {'power_output_calc': fixed_calculation_tool()}
        _events, _messages, run_state = self._run_chat(mock_model, tools, max_tool_rounds=2)
        self.assertEqual(run_state['status'], 'FAILED')
        self.assertEqual(run_state['code'], 'TOOL_MAX_ROUNDS_EXCEEDED')


if __name__ == '__main__':
    unittest.main()
