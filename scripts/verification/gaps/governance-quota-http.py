#!/usr/bin/env python3
"""通过真实运行HTTP验证WARN/BLOCK/停用，仅新增隔离资源，不保存正文或凭证。"""
import argparse
import datetime as dt
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import subprocess
import sys
import threading
import time
import uuid

# 复用HTTP客户端时禁止在共享脚本目录生成__pycache__，本任务只写独立证据目录。
sys.dont_write_bytecode = True
from workbench_http import Client

ROOT = Path(__file__).resolve().parents[3]
OUTPUT = ROOT / 'evidence/gaps/governance-quota-http'
TOKENS = {'prompt_tokens': 20, 'completion_tokens': 5, 'total_tokens': 25}
TERMINAL = {'COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'}


def digest(path):
    """流式计算文件摘要，读取当前构建和运行JAR但不解包或重建。"""
    result = hashlib.sha256()
    with path.open('rb') as source:
        for block in iter(lambda: source.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def frozen_files():
    """冻结服务源文件、根POM及构建/运行JAR，验证期间发生变化就拒绝成功结论。"""
    paths = [*(ROOT / 'server/src/main').rglob('*'), ROOT / 'server/pom.xml',
             ROOT / 'server/target/newplatform-server-1.0.0.jar',
             ROOT / 'runtime/app/newplatform-server-1.0.0.jar']
    return {str(path.relative_to(ROOT)): digest(path) for path in sorted(paths) if path.is_file()}


def process_identity():
    """只读取本平台PID和启动时间，不输出可能携带环境或凭证的进程参数。"""
    pid = int((ROOT / 'runtime/pids/backend.pid').read_text().strip())
    result = subprocess.run(['ps', '-p', str(pid), '-o', 'pid=,lstart='],
                            capture_output=True, text=True, check=True)
    return {'pid': pid, 'identity': result.stdout.strip()}


def fingerprint(value):
    """配额和用户快照仅存摘要，用来核对本脚本没有更改既有记录。"""
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


class FixtureServer(ThreadingHTTPServer):
    """绑定随机loopback端口，只记录本次新模型的请求次数和协议布尔值。"""
    daemon_threads = True

    def __init__(self, model):
        """操作系统分配端口，避免抢占其他验收脚本的固定fixture。"""
        super().__init__(('127.0.0.1', 0), Provider)
        self.model = model
        self.lock = threading.Lock()
        self.facts = []
        self.errors = []

    def snapshot(self):
        """返回不含消息、输出正文和请求头的计数快照。"""
        with self.lock:
            return {'requests': len(self.facts), 'facts': [dict(row) for row in self.facts],
                    'errors': list(self.errors)}

    def handle_error(self, request, address):
        """异常只保留类型，禁止默认traceback间接输出请求数据。"""
        with self.lock:
            self.errors.append(type(sys.exc_info()[1]).__name__)


class Provider(BaseHTTPRequestHandler):
    """提供OpenAI SSE协议响应，真实AgentScope仍经HTTP执行和结算。"""
    def log_message(self, *args):
        """不记录请求路径以外的访问日志、认证头或正文。"""
        return

    def do_POST(self):
        """立即丢弃模型消息，仅保留路由、模型匹配和stream标记。"""
        request = json.loads(self.rfile.read(int(self.headers.get('Content-Length', '0'))))
        fact = {'pathMatches': self.path == '/v1/chat/completions',
                'modelMatches': request.get('model') == self.server.model,
                'streamEnabled': request.get('stream') is True, 'usageSent': False}
        del request
        with self.server.lock:
            self.server.facts.append(fact)
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-cache')
        self.end_headers()
        header = {'id': 'gap-governance-quota', 'object': 'chat.completion.chunk',
                  'created': int(time.time()), 'model': self.server.model}
        chunk = {**header, 'choices': [{'index': 0, 'delta': {'role': 'assistant', 'content': 'ok'},
                                        'finish_reason': None}]}
        self.wfile.write(('data: ' + json.dumps(chunk) + '\n\n').encode())
        self.wfile.flush()
        chunk = {**header, 'choices': [{'index': 0, 'delta': {}, 'finish_reason': 'stop'}],
                 'usage': TOKENS}
        self.wfile.write(('data: ' + json.dumps(chunk) + '\n\ndata: [DONE]\n\n').encode())
        self.wfile.flush()
        with self.server.lock:
            fact['usageSent'] = True


def wait_value(fetch, accept, name, seconds=20):
    """轮询真实HTTP终态，失败只报告固定阶段名，不保存完整响应。"""
    deadline = time.monotonic() + seconds
    while True:
        value = fetch()
        if accept(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError(name)
        time.sleep(0.1)


def main():
    """按WARN两次、同规则BLOCK拒绝、停用后恢复的顺序验收，并保留隔离记录。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--base-url', default='http://127.0.0.1:18080')
    args = parser.parse_args()
    suffix = dt.datetime.now(dt.timezone.utc).strftime('%Y%m%dT%H%M%SZ') + '-' + uuid.uuid4().hex[:8]
    prefix = 'gap-governance-quota-http-' + suffix
    output = OUTPUT / suffix
    output.mkdir(parents=True)
    report = {'cwd': str(ROOT), 'command': ['/usr/bin/python3', 'scripts/verification/gaps/governance-quota-http.py',
                                          '--base-url', args.base_url],
              'pythonExecutable': sys.executable, 'prefix': prefix, 'checks': [], 'runs': [],
              'scriptSha256': digest(Path(__file__)), 'startedAt': dt.datetime.now(dt.timezone.utc).isoformat(),
              'limitations': ['本地OpenAI SSE协议fixture验证真实HTTP和账本，不代表真实外部模型质量',
                              '隔离模型/Agent/配额/会话/运行/通知保留，不删除记录；最终配额为disabled']}
    fixture = None
    thread = None
    before = None
    process = None
    admin = None
    old_quotas = None
    old_users = None
    stage = 'snapshot-current-artifact'
    exit_code = 1

    def check(name, condition):
        """每个验收条件明确记录真假，任一失败即停止依赖该条件的后续调用。"""
        report['checks'].append({'name': name, 'passed': bool(condition)})
        print(('PASS ' if condition else 'FAIL ') + name, flush=True)
        if not condition:
            raise AssertionError(name)

    try:
        before = frozen_files()
        process = process_identity()
        report['sourceSha256'] = before
        report['processBefore'] = process
        report['currentJarSha256'] = before['runtime/app/newplatform-server-1.0.0.jar']
        check('running-jar-matches-built-jar', report['currentJarSha256'] == before['server/target/newplatform-server-1.0.0.jar'])
        stage = 'authenticate-admin'
        admin = Client(args.base_url, 'admin')
        check('mock-mode-and-admin-identity', admin.call('GET', '/auth/mode').get('mode') == 'mock'
              and admin.call('GET', '/auth/me').get('userId') == 'admin')
        old_quotas = {row['id']: fingerprint(row) for row in admin.call('GET', '/operations/quotas')}
        old_users = {row['id']: fingerprint(row) for row in admin.call('GET', '/identity/users')}
        report['existingQuotaSha256'] = old_quotas
        report['existingUserSha256'] = old_users
        quota_id = prefix + '-quota'
        check('unique-quota-id-not-existing', quota_id not in old_quotas)
        fixture = FixtureServer(prefix + '-model')
        thread = threading.Thread(target=fixture.serve_forever, daemon=True)
        thread.start()
        report['fixturePort'] = fixture.server_port

        def resource(kind, name, config):
            """仅创建本轮唯一前缀的模型和Agent，并经原生资源发布入口固定版本。"""
            created = admin.call('POST', '/resources', {'type': kind, 'name': prefix + '-' + name,
                                'description': '隔离配额HTTP验收', 'config': config, 'bindings': []})
            report.setdefault('resources', {})[name] = created['id']
            published = admin.call('POST', '/resources/' + created['id'] + '/publish', {})
            check(name + '-published', published.get('status') == 'PUBLISHED' and published.get('publishedVersion', 0) >= 1)
            return published['id']

        stage = 'create-isolated-resources'
        model_id = resource('MODEL', 'model', {'baseUrl': 'http://127.0.0.1:' + str(fixture.server_port) + '/v1',
                            'model': fixture.model, 'capabilities': ['CHAT'], 'maxTokens': 64, 'timeoutSeconds': 20})
        agent_id = resource('AGENT', 'agent', {'modelId': model_id, 'maxSteps': 2})
        rule = {'id': quota_id, 'subjectType': 'USER', 'subjectId': 'admin', 'modelId': model_id,
                'capability': 'CHAT', 'period': 'TOTAL', 'maxCalls': 1, 'enforcement': 'WARN', 'enabled': True}
        report['quotaId'] = quota_id
        report['ruleVersions'] = []

        def save_rule(mode, enabled):
            """仅更新本脚本刚创建的同一条USER+新模型规则，不接触其他配额。"""
            saved = admin.call('POST', '/operations/quotas', {**rule, 'enforcement': mode, 'enabled': enabled})
            projected = {key: saved.get(key) for key in rule}
            report['ruleVersions'].append(projected)
            check('rule-' + mode.lower() + '-' + ('enabled' if enabled else 'disabled'),
                  projected == {**rule, 'enforcement': mode, 'enabled': enabled})

        def personal():
            """只返回本轮规则和新模型的本人账本投影，其他正文不进入证据。"""
            value = admin.call('GET', '/me/usage')
            return {'quota': next((row for row in value['quotas'] if row['id'] == quota_id), None),
                    'usage': [row for row in value['usage'] if row.get('modelId') == model_id]}

        def ledger():
            """从实际计量接口选出本轮模型记录，绝不推算提供商调用次数。"""
            return [row for row in admin.call('GET', '/operations/usage') if row.get('modelId') == model_id]

        def notifications():
            """通知仅在内存匹配本轮quotaId，证据排除content和其他用户消息。"""
            return [row for row in admin.call('GET', '/notifications') if row.get('quotaId') == quota_id]

        def run(label):
            """每阶段新建会话，经真实SSE入口完成一次Agent执行；只保存状态和事件类型。"""
            session = admin.call('POST', '/sessions', {'title': prefix + '-' + label, 'agentId': agent_id})
            events = admin.call('POST', '/sessions/' + session['id'] + '/runs',
                                {'resourceId': agent_id, 'input': 'quota protocol probe', 'attachmentIds': [],
                                 'clientRequestId': prefix + '-' + label})
            run_ids = {event.get('runId') for event in events if event.get('runId')}
            check(label + '-single-run-sse', len(run_ids) == 1)
            run_id = next(iter(run_ids))
            snapshot = wait_value(lambda: admin.call('GET', '/runs/' + run_id),
                                  lambda value: value.get('status') in TERMINAL, label + '-terminal')
            value = {'label': label, 'runId': run_id, 'sessionId': session['id'],
                     'status': snapshot.get('status'), 'errorCode': snapshot.get('errorCode'),
                     'eventTypes': [event.get('type') for event in events],
                     'providerRequests': fixture.snapshot()['requests']}
            report['runs'].append(value)
            return value

        def settled(name, expected, run_ids):
            """要求每个真实提供商请求只对应一条已结算账本，Token必须等于fixture原始用量。"""
            rows = wait_value(ledger, lambda value: len(value) >= expected and
                              all(row.get('status') != 'RESERVED' for row in value), name)
            check(name, len(rows) == expected and {row['runId'] for row in rows} == set(run_ids)
                  and all(row.get('status') == 'SETTLED' and row.get('outcome') == 'SUCCEEDED'
                          and row.get('userId') == 'admin' and row.get('capability') == 'CHAT'
                          and row.get('inputTokens') == TOKENS['prompt_tokens']
                          and row.get('outputTokens') == TOKENS['completion_tokens']
                          and row.get('totalTokens') == TOKENS['total_tokens']
                          and row.get('reservedTokens') == 0 for row in rows))
            report.setdefault('ledgerByStage', {})[name] = rows
            return rows

        stage = 'warn-initial-state'
        save_rule('WARN', True)
        initial = personal()
        check('warn-rule-in-personal-usage-before-calls', initial['quota'] is not None
              and initial['quota']['enforcement'] == 'WARN' and initial['quota']['consumed']['calls'] == 0
              and initial['usage'] == [] and notifications() == [])
        stage = 'warn-first-call'
        first = run('warn-first')
        check('warn-first-completed-provider-once', first['status'] == 'COMPLETED'
              and 'run.completed' in first['eventTypes'] and 'message.delta' in first['eventTypes']
              and first['providerRequests'] == 1)
        settled('warn-first-settled', 1, [first['runId']])
        check('at-threshold-no-warning', notifications() == [] and personal()['quota']['consumed']['calls'] == 1)
        stage = 'warn-second-call'
        second = run('warn-second')
        check('warn-second-over-limit-completed-provider-twice', second['status'] == 'COMPLETED'
              and 'run.completed' in second['eventTypes'] and 'message.delta' in second['eventTypes']
              and second['providerRequests'] == 2)
        warn_ledger = settled('warn-second-settled', 2, [first['runId'], second['runId']])
        alerts = wait_value(notifications, bool, 'warn-notification')
        check('second-call-warning-notification', len(alerts) == 1 and alerts[0].get('runId') == second['runId']
              and alerts[0].get('title') == '配额阈值告警' and alerts[0].get('period') == 'TOTAL')
        report['warningNotification'] = {key: alerts[0].get(key) for key in ('id', 'runId', 'quotaId', 'period', 'createdAt')}
        usage = personal()
        check('warn-metering-exceeds-limit-with-real-tokens', usage['quota']['consumed']['calls'] == 2
              and usage['quota']['consumed']['tokens'] == 50 and usage['quota']['maxCalls'] == 1
              and usage['quota']['consumed']['concurrent'] == 0 and usage['quota']['enforcement'] == 'WARN')
        report['warnConsumed'] = usage['quota']['consumed']
        stage = 'same-rule-block-call'
        save_rule('BLOCK', True)
        blocked = run('block')
        check('block-run-failed-quota-exceeded-before-provider', blocked['status'] == 'FAILED'
              and blocked['errorCode'] == 'QUOTA_EXCEEDED' and 'run.failed' in blocked['eventTypes']
              and 'message.delta' not in blocked['eventTypes'] and blocked['providerRequests'] == 2)
        current = ledger()
        check('block-no-new-ledger-or-provider-request', fingerprint(current) == fingerprint(warn_ledger)
              and all(row['runId'] != blocked['runId'] for row in current) and fixture.snapshot()['requests'] == 2)
        block_personal = personal()
        check('block-keeps-consumed-two-and-mode-block', block_personal['quota']['enforcement'] == 'BLOCK'
              and block_personal['quota']['consumed']['calls'] == 2 and block_personal['quota']['consumed']['tokens'] == 50)
        stage = 'same-rule-disabled-call'
        save_rule('BLOCK', False)
        check('disabled-rule-retained-in-admin-list', any(row.get('id') == quota_id and row.get('enabled') is False
              for row in admin.call('GET', '/operations/quotas')))
        check('disabled-rule-removed-from-personal-applicable-rules', personal()['quota'] is None)
        resumed = run('disabled')
        check('disabled-rule-allows-completed-provider-third-request', resumed['status'] == 'COMPLETED'
              and 'run.completed' in resumed['eventTypes'] and 'message.delta' in resumed['eventTypes']
              and resumed['providerRequests'] == 3)
        rows = settled('disabled-call-settled', 3, [first['runId'], second['runId'], resumed['runId']])
        usage = personal()
        check('disabled-personal-usage-retains-three-real-calls', usage['quota'] is None and len(usage['usage']) == 3
              and sum(row.get('totalTokens', 0) for row in usage['usage']) == 75
              and {row['id'] for row in usage['usage']} == {row['id'] for row in rows})
        facts = wait_value(fixture.snapshot, lambda value: value['requests'] == 3
                           and all(row['usageSent'] for row in value['facts']), 'fixture-stream-finished')
        check('all-provider-requests-match-new-streaming-model', facts['requests'] == 3 and facts['errors'] == []
              and all(all(row.values()) for row in facts['facts']))
        report['finalProviderRequests'] = facts['requests']
        exit_code = 0
    except Exception as error:
        report['failure'] = {'errorType': type(error).__name__, 'stage': stage}
        print('GOVERNANCE_QUOTA_HTTP_ERROR ' + type(error).__name__ + ' stage=' + stage, flush=True)
    finally:
        if fixture is not None:
            fixture.shutdown()
            fixture.server_close()
            if thread is not None:
                thread.join(timeout=3)
            report['provider'] = fixture.snapshot()
            report['ownFixtureClosed'] = fixture.socket.fileno() == -1 and not thread.is_alive()
        # 即使中途失败也核对冻结范围，任何变化都使当前结果失效，不覆盖或回滚其他任务。
        try:
            unchanged = before is not None and before == frozen_files()
            stable_process = process is not None and process == process_identity()
            check('production-sources-and-jars-unchanged', unchanged)
            check('backend-process-unchanged', stable_process)
            report['sourcesAndJarsUnchanged'] = unchanged
            report['backendProcessUnchanged'] = stable_process
            if admin is not None and old_quotas is not None:
                after_quotas = {row['id']: fingerprint(row) for row in admin.call('GET', '/operations/quotas')}
                check('all-existing-quotas-unchanged', all(after_quotas.get(key) == value for key, value in old_quotas.items()))
            if admin is not None and old_users is not None:
                after_users = {row['id']: fingerprint(row) for row in admin.call('GET', '/identity/users')}
                check('all-existing-users-unchanged', all(after_users.get(key) == value for key, value in old_users.items()))
            if fixture is not None:
                check('only-own-random-port-fixture-closed', report['ownFixtureClosed'])
        except Exception as error:
            exit_code = 1
            report['finalizationFailure'] = {'errorType': type(error).__name__}
        report.update(exitCode=exit_code, passed=sum(row['passed'] for row in report['checks']),
                      failed=sum(not row['passed'] for row in report['checks']),
                      finishedAt=dt.datetime.now(dt.timezone.utc).isoformat())
        (output / 'result.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('GOVERNANCE_QUOTA_HTTP_' + ('PASSED' if exit_code == 0 else 'FAILED')
          + ' checks=' + str(report['passed']) + ' evidence=' + str(output.relative_to(ROOT)), flush=True)
    return exit_code


if __name__ == '__main__':
    raise SystemExit(main())
