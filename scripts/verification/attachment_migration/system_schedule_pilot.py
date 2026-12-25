#!/usr/bin/env python3
"""两项内置附件计划的隔离验收。仅使用本脚本新建的空库、回环服务和合成资料。

prepare 创建独立 PG9.2 容器和 Qdrant/夹具进程，不启动业务应用；start 必须显式提供
已完成构建的 JAR。所有启动配置和临时连接凭据保存在 0700 试点目录，证据只包含合成
业务回执与无凭据命令。脚本不会读取仓库私有配置或既有试点数据，不修改主 target。
"""
import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
from http.server import ThreadingHTTPServer
import json
import os
from pathlib import Path
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import traceback
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, urlopen
from zoneinfo import ZoneInfo

from pilot_fixture import Fixture
from pilot_http import Pilot, rows


REPO = Path(__file__).resolve().parents[3]
IDS = ("system-investment-attachments", "system-metal-attachments")
EMBEDDING_MODEL = "attachment-file-embedding"
VISION_MODEL = "attachment-file-vision"
os.umask(0o077)


def private_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")
    path.chmod(0o600)


def http(url, body=None, method=None):
    request = Request(url, None if body is None else json.dumps(body).encode(),
                      {"Content-Type": "application/json"}, method=method)
    with urlopen(request, timeout=15) as response:
        data = response.read()
        try:
            return json.loads(data)
        except json.JSONDecodeError:
            return data.decode()


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Environment:
    def __init__(self, trial, output):
        self.trial = Path(trial).resolve()
        self.output = Path(output).resolve()
        self.path = self.trial / "environment.private.json"
        self.meta = json.loads(self.path.read_text()) if self.path.exists() else {}
        self.output.mkdir(parents=True, exist_ok=True)

    def save(self):
        private_json(self.path, self.meta)

    def command(self, args, label, content=None, timeout=90):
        result = subprocess.run(args, input=content, text=True, capture_output=True, timeout=timeout)
        # 命令数组不含凭据；SQL 正文与 stdout 不写入公开证据。
        with (self.output / "commands.jsonl").open("a") as stream:
            stream.write(json.dumps({"label": label, "command": args, "exitCode": result.returncode}) + "\n")
        if result.returncode:
            (self.trial / "command-failure.private.log").write_text(result.stdout + result.stderr)
            raise RuntimeError(label + " failed, exit=" + str(result.returncode))
        return result.stdout.strip()

    def sql(self, statement, label="isolated SQL", database=None):
        assert self.meta["postgresContainer"].startswith("np-system-schedule-")
        assert self.meta["database"].startswith("schedule_pilot_")
        args = ["docker", "exec", "-i", self.meta["postgresContainer"], "psql", "-X", "-qAt",
                "-U", "postgres", "-d", database or self.meta["database"], "-v", "ON_ERROR_STOP=1"]
        return self.command(args, label, "SET search_path TO newplatform;\n" + statement)

    def spawn(self, kind, args):
        with (self.trial / "logs" / (kind + ".log")).open("ab") as log:
            process = subprocess.Popen(args, cwd=self.trial, stdin=subprocess.DEVNULL, stdout=log,
                                       stderr=subprocess.STDOUT, start_new_session=True,
                                       env={"PATH": os.environ.get("PATH", "/usr/bin:/bin"),
                                            "LANG": "en_US.UTF-8", "TMPDIR": str(self.trial / "tmp"), "PYTHONDONTWRITEBYTECODE": "1"})
        self.meta[kind + "Pid"] = process.pid
        self.meta[kind + "CommandMarker"] = args[0] if kind != "app" else str(self.trial / "app.jar")
        self.save()
        return process

    def ready(self, url, process=None, timeout=60):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            if process is not None and process.poll() is not None:
                raise RuntimeError("own process exited during readiness; see private logs")
            try:
                return http(url)
            except (OSError, ValueError):
                time.sleep(0.25)
        raise RuntimeError("loopback readiness timed out: " + urlsplit(url).path)

    def write_config(self):
        m = self.meta
        # JSON 是 YAML 的子集；避免依赖额外 YAML 包。配置文件位于受限临时目录。
        config = {
            "server": {"address": "127.0.0.1", "port": m["applicationPort"]},
            "spring": {"application": {"name": "system-schedule-isolated-pilot"},
                       "main": {"web-application-type": "reactive"},
                       "datasource": {"url": "jdbc:postgresql://127.0.0.1:" + str(m["postgresPort"]) + "/" + m["database"] + "?currentSchema=newplatform",
                                      "username": "np_schedule_app", "password": m["appPassword"],
                                      "hikari": {"maximum-pool-size": 12}},
                       "codec": {"max-in-memory-size": "32MB"}},
            "platform": {"runtime-directory": str(self.trial / "app-data"), "identity-mode": "simulated",
                         "bootstrap-admin-user-id": "star", "credentials": {"encryption-key": m["encryptionKey"]},
                         "userhub": {"base-url": m["fixtureUrl"], "authentication": "none", "credential-ref": "", "department-sync-cron": "-"},
                         "mims": {"base-url": m["fixtureUrl"]},
                         "schedules": {"poll-ms": 250},
                         "memory": {"embedding-model-id": "", "qdrant-url": m["qdrantUrl"], "qdrant-credential-ref": ""},
                         "knowledge": {"qdrant-url": m["fixtureUrl"],
                                       "docling": {"base-url": "", "api-key": ""},
                                       "vector": {"type": "QDRANT", "url": m["vectorUrl"], "api-key": m["connectionKeys"]["vector"], "credential-ref": ""},
                                       "attachment-automation": {"embedding": {"url": m["embeddingUrl"] + "/v1", "model": EMBEDDING_MODEL, "api-key": m["connectionKeys"]["embedding"]},
                                                                 "vision": {"url": m["visionUrl"] + "/v1", "model": VISION_MODEL, "api-key": m["connectionKeys"]["vision"]}}},
                         "files": {"backend": "database"}},
            "agent": {"external-api": {"base-url": m["fixtureUrl"], "ak": "schedule-pilot-synthetic", "sk": "synthetic-only"}},
            "logging": {"level": {"root": "INFO", "io.agentscope": "WARN"}}}
        automation = config["platform"]["knowledge"]["attachment-automation"]
        if m.get("explicitPolicy"):
            automation["policy-resource-id"] = m["policyResourceId"]
        missing = m.get("missingConfig")
        if missing:
            section, field = missing.split(".")
            if field == "*":
                automation[section] = {}
            else:
                automation[section].pop(field)
        private_json(self.trial / "application-pilot.yml", config)

    def prepare(self, qdrant_source):
        assert not self.path.exists(), "请使用新的专属试点目录"
        self.trial.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.trial.chmod(0o700)
        for name in ("logs", "tmp", "app-data", "qdrant-data", "fixture"):
            (self.trial / name).mkdir(mode=0o700)
        suffix = secrets.token_hex(5)
        self.meta = {"postgresContainer": "np-system-schedule-" + suffix, "database": "schedule_pilot_" + suffix,
                     "postgresPort": free_port(), "qdrantPort": free_port(), "fixturePort": free_port(), "applicationPort": free_port(),
                     "embeddingPort": free_port(), "visionPort": free_port(), "vectorPort": free_port(),
                     "appPassword": secrets.token_urlsafe(30), "encryptionKey": base64.b64encode(secrets.token_bytes(32)).decode(),
                     "connectionKeys": {kind: secrets.token_urlsafe(30) for kind in ("embedding", "vision", "vector")}, "keyGeneration": 1,
                     "createdAt": datetime.now(timezone.utc).isoformat(), "baselineHashes": {}}
        m = self.meta
        for key, port in (("fixtureUrl", "fixturePort"), ("qdrantUrl", "qdrantPort"), ("baseUrl", "applicationPort"),
                          ("embeddingUrl", "embeddingPort"), ("visionUrl", "visionPort"), ("vectorUrl", "vectorPort")):
            m[key] = "http://127.0.0.1:" + str(m[port])
        self.save()
        pg_env = self.trial / "postgres.private.env"
        pg_env.write_text("POSTGRES_PASSWORD=" + secrets.token_urlsafe(30) + "\nPOSTGRES_DB=postgres\n")
        pg_env.chmod(0o600)
        self.command(["docker", "image", "inspect", "postgres:9.2"], "verify cached PostgreSQL 9.2 image")
        self.command(["docker", "run", "-d", "--name", m["postgresContainer"], "--label", "purpose=system-schedule-pilot",
                      "-p", "127.0.0.1:" + str(m["postgresPort"]) + ":5432", "--env-file", str(pg_env), "postgres:9.2"], "start own PostgreSQL")
        for _ in range(100):
            try:
                version = self.sql("SELECT current_setting('server_version_num');", "PostgreSQL readiness", "postgres")
                pid = self.command(["docker", "exec", m["postgresContainer"], "head", "-n", "1", "/var/lib/postgresql/data/postmaster.pid"], "verify final PostgreSQL PID")
                if version.startswith("902") and pid == "1":
                    break
            except RuntimeError:
                pass
            time.sleep(0.3)
        else:
            raise RuntimeError("PostgreSQL readiness timed out")
        self.sql("CREATE ROLE np_schedule_app LOGIN PASSWORD '" + m["appPassword"] + "';\nCREATE DATABASE " + m["database"] + " OWNER np_schedule_app;", "create fresh target database", "postgres")
        self.sql("CREATE SCHEMA newplatform AUTHORIZATION np_schedule_app;", "create empty schema")
        for relative in ("db/newplatform_ddl.sql", "db/newplatform_runtime_dml.sql"):
            source = REPO / relative
            self.sql("SET ROLE np_schedule_app;\n" + source.read_text(), "apply " + relative)
            m["baselineHashes"][relative] = hashlib.sha256(source.read_bytes()).hexdigest()
        binary = self.trial / "qdrant"
        shutil.copyfile(qdrant_source, binary)
        binary.chmod(0o700)
        m["qdrantBinarySha256"] = hashlib.sha256(binary.read_bytes()).hexdigest()
        private_json(self.trial / "qdrant.yml", {"storage": {"storage_path": str(self.trial / "qdrant-data"), "snapshots_path": str(self.trial / "qdrant-snapshots")},
                                                 "service": {"host": "127.0.0.1", "http_port": m["qdrantPort"], "grpc_port": None}, "telemetry_disabled": True})
        vector = self.spawn("qdrant", [str(binary), "--config-path", str(self.trial / "qdrant.yml")])
        self.ready(m["qdrantUrl"] + "/healthz", vector)
        fixture = self.spawn("fixture", [sys.executable, str(Path(__file__).resolve()), "fixture", "--trial", str(self.trial), "--output", str(self.output), "--port", str(m["fixturePort"])])
        m["fixtureCommandMarker"] = str(Path(__file__).resolve())
        self.ready(m["fixtureUrl"] + "/health", fixture)
        self.write_config()
        self.save()
        safe = {key: m[key] for key in ("postgresContainer", "database", "createdAt", "baseUrl", "fixtureUrl", "qdrantUrl", "embeddingUrl", "visionUrl", "vectorUrl", "baselineHashes", "qdrantBinarySha256")}
        safe["distinctSyntheticKeys"] = len(set(m["connectionKeys"].values())) == 3
        safe["boundary"] = "fresh task-owned PostgreSQL/Qdrant only; synthetic HTTP/models; no existing data or private configuration"
        private_json(self.output / "environment.json", safe)
        print(json.dumps({"status": "PREPARED", "trial": str(self.trial), "evidence": str(self.output), "baseUrl": m["baseUrl"]}), flush=True)

    def start(self, jar=None, expected_sha256=None):
        if jar:
            source = Path(jar).resolve()
            assert source.is_file() and source.suffix == ".jar"
            digest = hashlib.sha256(source.read_bytes()).hexdigest()
            assert not expected_sha256 or digest == expected_sha256, "候选 JAR SHA256 不匹配，拒绝启动"
            shutil.copyfile(source, self.trial / "app.jar")
            assert hashlib.sha256((self.trial / "app.jar").read_bytes()).hexdigest() == digest
            self.meta["jarSha256"] = digest
        assert (self.trial / "app.jar").exists(), "必须显式提供最终构建 JAR"
        java_home = self.command(["/usr/libexec/java_home", "-v", "21"], "resolve JDK21")
        self.meta["javaVersion"] = self.command([java_home + "/bin/java", "--version"], "verify JDK21")
        assert self.meta["javaVersion"].startswith(("java 21", "openjdk 21"))
        self.write_config()
        app = self.spawn("app", [java_home + "/bin/java", "-jar", str(self.trial / "app.jar"), "--spring.config.location=file:" + str(self.trial / "application-pilot.yml")])
        self.ready(self.meta["baseUrl"] + "/api/health", app, 120)
        self.save()
        private_json(self.output / "application-build.json", {"jarSha256": self.meta["jarSha256"], "javaVersion": self.meta["javaVersion"], "baseUrl": self.meta["baseUrl"]})
        print(json.dumps({"status": "APPLICATION_READY", "pid": app.pid, "baseUrl": self.meta["baseUrl"], "jarSha256": self.meta["jarSha256"]}), flush=True)

    def stop_app(self):
        pid = self.meta.get("appPid")
        if not pid:
            return
        current = subprocess.run(["ps", "-p", str(pid), "-o", "command="], text=True, capture_output=True)
        if not current.stdout.strip():
            return
        assert self.meta["appCommandMarker"] in current.stdout, "PID 已不属于本脚本，拒绝停止"
        os.kill(pid, signal.SIGTERM)
        for _ in range(100):
            status = subprocess.run(["ps", "-p", str(pid), "-o", "stat="], text=True, capture_output=True).stdout.strip()
            if not status or status.startswith("Z"):
                self.meta.pop("appPid", None)
                self.save()
                return
            time.sleep(0.2)
        raise RuntimeError("own application did not stop within 20 seconds")

    def restart_fixture(self):
        pid = self.meta["fixturePid"]
        current = subprocess.run(["ps", "-p", str(pid), "-o", "command="], text=True, capture_output=True).stdout
        assert self.meta["fixtureCommandMarker"] in current and str(self.trial) in current
        os.kill(pid, signal.SIGTERM)
        for _ in range(100):
            with socket.socket() as probe:
                if probe.connect_ex(("127.0.0.1", self.meta["fixturePort"])) != 0:
                    break
            time.sleep(0.1)
        fixture_process = self.spawn("fixture", [sys.executable, str(Path(__file__).resolve()), "fixture", "--trial", str(self.trial), "--output", str(self.output), "--port", str(self.meta["fixturePort"])])
        self.meta["fixtureCommandMarker"] = str(Path(__file__).resolve())
        self.save()
        self.ready(self.meta["fixtureUrl"] + "/health", fixture_process)
        self.write_config()
        print("OWN_FIXTURE_RESTARTED", flush=True)

    def pilot(self):
        return SchedulePilot(self, {"isolated": True, "baseUrl": self.meta["baseUrl"], "fixtureUrl": self.meta["fixtureUrl"], "qdrantUrl": self.meta["qdrantUrl"],
                                    "admin": {"userName": "star", "password": "staragent"},
                                    "reader": {"userName": "pilot_reader", "password": "pilot_readeragent"},
                                    "allowFixtureModels": True, "sqlCommand": ["docker", "exec", "-i", self.meta["postgresContainer"], "psql", "-X", "-qAt", "-U", "postgres", "-d", self.meta["database"], "-v", "ON_ERROR_STOP=1"]}, self.output / "http")

    def provision(self):
        pilot = self.pilot()
        admin = pilot.client("admin")
        pilot.provision(admin)
        self.meta["policyResourceId"] = pilot.state["policyResourceId"]
        self.save()
        print("PUBLISHED_DECOYS_AND_UNIQUE_POLICY_CONFIGURED", flush=True)

    def apply_sql(self, path):
        source = Path(path).resolve()
        assert source.is_file() and source.is_relative_to(REPO / "db")
        current = self.sql("SELECT current_database();", "verify own migration target")
        assert current == self.meta["database"]
        self.sql("SET ROLE np_schedule_app;\n" + source.read_text(), "apply isolated incremental " + source.name)
        self.meta.setdefault("additionalSql", []).append({"path": str(source.relative_to(REPO)), "sha256": hashlib.sha256(source.read_bytes()).hexdigest()})
        self.save()
        private_json(self.output / "additional-sql.json", self.meta["additionalSql"])
        print("ISOLATED_SQL_APPLIED " + source.name, flush=True)

    def cleanup(self):
        removed = []
        app_pid = self.meta.get("appPid")
        self.stop_app()
        removed.append({"kind": "application", "pid": app_pid, "wasTrackedAtCleanup": app_pid is not None, "stopped": True})
        for kind in ("fixture", "qdrant"):
            pid = self.meta.get(kind + "Pid")
            if not pid:
                removed.append({"kind": kind, "wasStarted": False})
                continue
            current = subprocess.run(["ps", "-p", str(pid), "-o", "command="], text=True, capture_output=True).stdout
            if current.strip():
                assert self.meta[kind + "CommandMarker"] in current and str(self.trial) in current, "PID 不再属于本试点"
                os.kill(pid, signal.SIGTERM)
                for _ in range(100):
                    status = subprocess.run(["ps", "-p", str(pid), "-o", "stat="], text=True, capture_output=True).stdout.strip()
                    if not status or status.startswith("Z"):
                        break
                    time.sleep(0.1)
                else:
                    raise RuntimeError("own " + kind + " did not stop")
            removed.append({"kind": kind, "pid": pid, "stopped": True})
        name = self.meta["postgresContainer"]
        owner = self.command(["docker", "inspect", "--format", '{{ index .Config.Labels "purpose" }}|{{.Name}}', name], "verify own PostgreSQL label before cleanup")
        assert owner == "system-schedule-pilot|/" + name
        mounts = json.loads(self.command(["docker", "inspect", "--format", "{{json .Mounts}}", name], "record own anonymous PostgreSQL volumes"))
        volumes = [mount["Name"] for mount in mounts if mount["Type"] == "volume"]
        self.command(["docker", "stop", "--time", "10", name], "stop own PostgreSQL")
        self.command(["docker", "rm", "--volumes", name], "remove own PostgreSQL container and its anonymous volumes")
        for volume in volumes:
            assert subprocess.run(["docker", "volume", "inspect", volume], capture_output=True).returncode != 0
        removed.append({"kind": "postgresContainer", "name": name, "removed": True, "anonymousVolumesRemoved": volumes})
        ports = {key: self.meta[key] for key in ("applicationPort", "fixturePort", "qdrantPort", "postgresPort", "embeddingPort", "visionPort", "vectorPort")}
        for port in ports.values():
            with socket.socket() as probe:
                assert probe.connect_ex(("127.0.0.1", port)) != 0, "own listener remains after cleanup"
        private_json(self.output / "cleanup.json", {"trial": str(self.trial), "resources": removed, "portsClosed": ports, "privateTemporaryFilesPreserved": True})
        print("OWN_RESOURCES_CLEANED " + str(self.trial), flush=True)


def fixture(trial, port):
    state = Fixture(Path(trial) / "fixture")
    state.control["listDelayMs"] = 0
    state.control["globalUrlVersion"] = 1
    environment = json.loads((Path(trial) / "environment.private.json").read_text())
    parent = state.handler()

    class Handler(parent):
        service = "business"

        def credential(self):
            # 每个上游只接受自己的合成 key；证据仅保留比较结果和轮换代次。
            private = json.loads((Path(trial) / "environment.private.json").read_text())
            expected = private["connectionKeys"][self.service]
            actual = self.headers.get("api-key", "") if self.service == "vector" else self.headers.get("Authorization", "").removeprefix("Bearer ")
            valid = secrets.compare_digest(actual, expected)
            state.record({"method": self.command, "path": "/credential-check/" + self.service,
                          "connection": self.service, "credentialAccepted": valid, "keyGeneration": private["keyGeneration"]})
            if not valid:
                super().send({"error": "synthetic upstream credential mismatch"}, 401)
            return valid

        def vector_proxy(self):
            if self.service != "vector" or not self.path.startswith("/collections"):
                return False
            if not self.credential():
                return True
            content = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            request = Request(environment["qdrantUrl"] + self.path, content or None,
                              {"Content-Type": "application/json"}, method=self.command)
            try:
                response = urlopen(request, timeout=30)
            except HTTPError as error:
                response = error
            with response:
                state.record({"method": self.command, "path": "/qdrant" + self.path, "status": response.code, "realVectorService": True})
                super().send(response.read(), response.code, response.headers.get("Content-Type", "application/json"))
            return True

        def do_GET(self):
            if not self.vector_proxy():
                super().do_GET()

        def do_POST(self):
            if not self.vector_proxy():
                if self.path in ("/v1/embeddings", "/v1/chat/completions"):
                    expected_service = "embedding" if self.path.endswith("/embeddings") else "vision"
                    if self.service != expected_service:
                        return super().send({"error": "model request reached the wrong upstream"}, 404)
                    if not self.credential():
                        return
                if self.path in ("/gims/rest/getAttachmentCollection", "/gims/rest/getLoadDocData", "/mims/rest/open/attachments/list"):
                    time.sleep(state.control["listDelayMs"] / 1000)
                super().do_POST()

        def do_PUT(self):
            if not self.vector_proxy():
                super().send({"error": "unsupported fixture route"}, 404)

        def do_DELETE(self):
            if not self.vector_proxy():
                super().send({"error": "unsupported fixture route"}, 404)

        def send(self, value, status=200, mime="application/json", headers=None):
            # 选定的 A 初期附件上游无更新时间/版本；其余附件保留版本以验证真实变化。
            if self.path == "/gims/rest/getAttachmentCollection" and isinstance(value, dict):
                for item in value.get("list", []):
                    if any("OV-A/stage0/" in path for path in item.get("file", [])):
                        item.pop("updateAt", None)
                    elif state.control["projectVersion"] > 1 and any("OV-A/stage3/" in path for path in item.get("file", [])):
                        item["updateAt"] = "2026-11-22T00:00:" + f"{state.control['projectVersion']:02d}" + "Z"
            if self.path.startswith("/gims/rest/getLoadDocData") and isinstance(value, list) and state.control["globalUrlVersion"] > 1:
                for item in value:
                    if item.get("id") == 102:
                        item["fileUrl"] += "&downloadAddressRotation=" + str(state.control["globalUrlVersion"])
            return super().send(value, status, mime, headers)

    servers = []
    for kind in ("embedding", "vision", "vector"):
        upstream_handler = type(kind.title() + "Handler", (Handler,), {"service": kind})
        upstream = ThreadingHTTPServer(("127.0.0.1", environment[kind + "Port"]), upstream_handler)
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        servers.append(upstream)
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    private_json(Path(trial) / "fixture-ready.json", {"port": server.server_port, "synthetic": True})
    server.serve_forever()


class SchedulePilot(Pilot):
    def __init__(self, environment, settings, output):
        super().__init__(settings, output)
        self.environment = environment

    def save(self, name, value):
        serialized = json.dumps(value, ensure_ascii=False)
        keys = list(self.environment.meta["connectionKeys"].values()) + self.environment.meta.get("previousConnectionKeys", [])
        assert not any(key in serialized for key in keys), "plaintext connection key found in evidence: " + name
        super().save(name, value)

    def provision(self, admin):
        if "policyResourceId" not in self.state:
            self.state["policyResourceId"] = self.create(admin, "TOOL", "附件文件连接试点唯一投资策略", {"kind": "KNOWLEDGE_POLICY", "policyType": "INVESTMENT_PROJECT_V1", "readOnly": True})["id"]
        if "decoyModelIds" not in self.state:
            self.state["decoyModelIds"] = []
            for index in range(3):
                model = self.create(admin, "MODEL", "附件文件连接干扰模型 " + str(index + 1),
                                    {"provider": "OPENAI", "baseUrl": self.environment.meta["embeddingUrl"] + "/v1",
                                     "model": "published-decoy-embedding-" + str(index + 1), "capabilities": ["EMBEDDING"], "dimension": 16})
                self.state["decoyModelIds"].append(model["id"])
        self.checkpoint()
        self.check("multiple-published-embedding-decoys-ready", len(self.state["decoyModelIds"]) == 3, {"resourceIds": self.state["decoyModelIds"]})

    def fixture_requests(self):
        return self.external(self.fixture + "/requests")

    def activity(self, offset, label):
        values = self.fixture_requests()[offset:]
        self.save("activity-" + label + ".json", values)
        return {"downloads": sum(value["method"] == "GET" and (value["path"].startswith("/gims/upload/") or value["path"].startswith("/mims/rest/open/attachments/download/")) for value in values),
                "embedding": sum(value["path"] == "/v1/embeddings" for value in values),
                "vision": sum(value["path"] == "/v1/chat/completions" for value in values),
                "vector": sum(value["path"].startswith("/qdrant/") for value in values),
                "projectLists": sum(value["path"] == "/gims/rest/getAttachmentCollection" for value in values),
                "globalLists": sum(value["path"] == "/gims/rest/getLoadDocData" for value in values),
                "metalLists": sum(value["path"] == "/mims/rest/open/attachments/list" for value in values)}

    def targets(self):
        text = self.environment.sql("SELECT row_to_json(t) FROM (SELECT source_kind AS kind,target_key AS \"projectId\",knowledge_resource_id AS \"resourceId\" FROM kb_attachment_target ORDER BY source_kind,target_key) t;", "read isolated attachment targets")
        return [json.loads(line) for line in text.splitlines()]

    def document_state(self, label):
        text = self.environment.sql("SELECT row_to_json(t) FROM (SELECT d.id,d.knowledge_resource_id,d.name,d.source_version,d.document_status,d.active_generation_id,d.latest_job_id,v.file_id FROM kb_document d JOIN kb_document_version v ON v.document_id=d.id AND v.source_version=d.source_version WHERE d.status_cd='VALID' ORDER BY d.id) t;", "document version snapshot " + label)
        state = {row["id"]: row for row in (json.loads(line) for line in text.splitlines())}
        self.save("documents-" + label + ".json", state)
        return state

    def model_state(self, label):
        statement = "SELECT row_to_json(t) FROM (SELECT r.id,r.published_version,r.published_revision_id,d.provider_model,d.max_tokens,(SELECT count(*) FROM asset_revision v WHERE v.resource_id=r.id AND v.revision_kind='PUBLISHED') AS versions FROM asset_resource r JOIN model_definition d ON d.revision_id=r.published_revision_id WHERE d.provider_model IN ('" + EMBEDDING_MODEL + "','" + VISION_MODEL + "') ORDER BY r.id) t;"
        state = [json.loads(line) for line in self.environment.sql(statement, "internal model state " + label).splitlines()]
        self.save("internal-models-" + label + ".json", state)
        return state

    def connection_proof(self, admin, label):
        requests = self.fixture_requests()
        credentials = [value for value in requests if value["path"].startswith("/credential-check/")]
        generation = self.environment.meta["keyGeneration"]
        for connection in ("embedding", "vision", "vector"):
            selected = [value for value in credentials if value.get("connection") == connection and value.get("keyGeneration") == generation]
            self.check(label + "-" + connection + "-own-key-accepted", bool(selected) and all(value["credentialAccepted"] for value in selected), {"connection": connection, "keyGeneration": generation, "acceptedRequests": len(selected)})
        embedding = [value for value in requests if value["path"] == "/v1/embeddings"]
        vision = [value for value in requests if value["path"] == "/v1/chat/completions"]
        self.check(label + "-configured-models-used-no-decoys", bool(embedding) and bool(vision) and all(value["model"] == EMBEDDING_MODEL for value in embedding) and all(value["model"] == VISION_MODEL for value in vision), {"embeddingRequests": len(embedding), "visionRequests": len(vision)})
        self.check(label + "-vision-default-max-output-16384", bool(vision) and all(value["maxTokens"] == 16384 for value in vision))
        models = self.model_state(label)
        self.check(label + "-internal-models-registered", len(models) == 2 and {value["provider_model"] for value in models} == {EMBEDDING_MODEL, VISION_MODEL}, models)
        text = self.environment.sql("SELECT row_to_json(t) FROM (SELECT model_resource_id,model_revision_id,model_version,provider_model,capability,outcome,accounting_status,total_tokens FROM meter_model_call WHERE provider_model IN ('" + EMBEDDING_MODEL + "','" + VISION_MODEL + "') ORDER BY created_at,id) t;", "read internal model metering " + label)
        calls = [json.loads(line) for line in text.splitlines()]
        self.save("model-metering-" + label + ".json", calls)
        self.check(label + "-normal-model-metering", bool(calls) and {value["provider_model"] for value in calls} == {EMBEDDING_MODEL, VISION_MODEL} and all(value["model_resource_id"] in {model["id"] for model in models} and value["model_revision_id"] and value["total_tokens"] is not None for value in calls), {"modelCalls": len(calls), "capabilities": sorted({value["capability"] for value in calls})})

    def search_same_model(self, admin, label):
        offset = len(self.fixture_requests())
        for target in self.targets():
            query = "MIMS_TEXT_FACT" if target["kind"] == "MIMS" else "GLOBAL_SHARED_FACT" if target["kind"] == "GLOBAL" else target["projectId"] + "_ONLY_FACT"
            result = admin.call("/knowledge-spaces/" + target["resourceId"] + "/search", {"query": query, "topK": 20})
            items = result.get("items", [])
            # 后续轮次刻意保留历史 FAILED 文档，其关键词回退可与正常向量命中并存。
            modes = {"VECTOR"} if label == "initial" else {"VECTOR", "MIXED"}
            self.check(label + "-search-results-" + target["resourceId"], result.get("mode") in modes and any(item.get("retrievalMode") == "VECTOR" for item in items), {"mode": result.get("mode"), "matches": len(items), "vectorMatches": sum(item.get("retrievalMode") == "VECTOR" for item in items)})
        values = self.fixture_requests()[offset:]
        embeddings = [value for value in values if value["path"] == "/v1/embeddings"]
        self.check(label + "-search-same-file-embedding-model", bool(embeddings) and all(value["model"] == EMBEDDING_MODEL for value in embeddings), {"model": EMBEDDING_MODEL, "requests": len(embeddings)})

    def plaintext_absent(self, admin, label):
        responses = {"files": admin.call("/files"), "resources": admin.call("/resources")}
        resources = rows(responses["resources"])
        responses["details"] = {value["id"]: {"resource": admin.call("/resources/" + value["id"]), "versions": admin.call("/resources/" + value["id"] + "/versions")} for value in resources}
        self.save("public-api-snapshots-" + label + ".json", responses)
        dump = self.environment.command(["docker", "exec", self.environment.meta["postgresContainer"], "pg_dump", "-U", "postgres", "--schema=newplatform", "--data-only", "--no-owner", self.environment.meta["database"]], "scan isolated database snapshot " + label)
        keys = list(self.environment.meta["connectionKeys"].values()) + self.environment.meta.get("previousConnectionKeys", [])
        database_clean = not any(key in dump for key in keys)
        files = [path for path in self.environment.output.rglob("*") if path.is_file()]
        evidence_clean = all(not any(key.encode() in path.read_bytes() for key in keys) for path in files)
        self.check(label + "-files-resources-snapshots-no-plaintext", database_clean and evidence_clean, {"databaseSnapshotSha256": hashlib.sha256(dump.encode()).hexdigest(), "snapshotBytes": len(dump.encode()), "evidenceFilesScanned": len(files), "publicResources": len(resources), "syntheticKeysChecked": len(keys)})

    def manual_default_connections(self, admin):
        counts = self.sql_snapshot("manual-default-before")
        documents = self.document_state("manual-default-before")
        for label, body in (("manual-omitted-resource-ids", {"kinds": ["PROJECT", "GLOBAL", "MIMS"]}),
                            ("manual-legacy-explicit-resource-ids", {"kinds": ["PROJECT", "GLOBAL", "MIMS"], "policyResourceId": self.state["policyResourceId"], "embeddingModelId": "system-attachment-embedding", "visionModelId": "system-attachment-vision"})):
            receipt = admin.call("/knowledge-attachment-migrations", body, timeout=300)
            self.save(label + ".json", receipt)
            self.check(label + "-accepted-no-failures", bool(receipt.get("targets")) and not receipt.get("failures"), {"targets": len(receipt.get("targets", [])), "failures": receipt.get("failures", [])})
        self.check("manual-default-and-explicit-models-keep-existing-versions", counts == self.sql_snapshot("manual-default-after") and documents == self.document_state("manual-default-after"))

    def rotate_keys_idempotent(self, admin):
        before_models = self.model_state("before-key-rotation")
        before_counts = self.sql_snapshot("before-key-rotation")
        before_docs = self.document_state("before-key-rotation")
        self.environment.stop_app()
        meta = self.environment.meta
        meta.setdefault("previousConnectionKeys", []).extend(meta["connectionKeys"].values())
        meta["connectionKeys"] = {kind: secrets.token_urlsafe(30) for kind in ("embedding", "vision", "vector")}
        meta["keyGeneration"] += 1
        self.environment.save()
        self.environment.start()
        admin = self.client("admin")
        self.stable_round(admin, "key-rotation-repeat")
        self.search_same_model(admin, "key-rotation")
        # 新增一个合成来源，确保轮换后的 vision key 也实际到达对应上游。
        self.control(mimsScenario="invalid", visionMode="facts")
        self.fire(admin, IDS[1], "key-rotation-new-synthetic-image")
        self.documents(admin, self.targets(), wait=True)
        self.control(mimsScenario="default")
        self.connection_proof(admin, "key-rotation")
        self.check("key-only-change-does-not-publish-model-version", before_models == self.model_state("after-key-rotation"))
        after_docs = self.document_state("after-key-rotation")
        self.check("key-only-change-preserves-existing-sources", all(after_docs.get(key) == value for key, value in before_docs.items()), {"existingDocuments": len(before_docs), "addedSyntheticDocument": len(after_docs) - len(before_docs), "baselineCounts": before_counts})
        self.plaintext_absent(admin, "after-key-rotation")
        return admin

    def wait_trigger(self, admin, schedule_id, trigger_id, label):
        deadline = time.monotonic() + 360
        while time.monotonic() < deadline:
            history = rows(admin.call("/schedules/" + schedule_id + "/triggers"))
            found = next((entry for entry in history if entry["id"] == trigger_id), None)
            if found and found["status"] not in ("CLAIMED", "RUNNING", "QUEUED"):
                self.save("trigger-" + label + ".json", found)
                return found
            time.sleep(0.3)
        raise RuntimeError("schedule trigger timed out: " + label)

    def fire(self, admin, schedule_id, label, request_id=None, expected_status="SUCCEEDED"):
        accepted = admin.call("/schedules/" + schedule_id + "/trigger", {"clientRequestId": request_id or "schedule-pilot-" + label})
        self.save("accepted-" + label + ".json", accepted)
        result = self.wait_trigger(admin, schedule_id, accepted["id"], label)
        self.check(label + "-completed", result.get("status") == expected_status, result)
        return result

    def security(self, admin, reader):
        listed = rows(admin.call("/schedules"))
        self.check("admin-normal-list-fixed-system-ids", {value["id"] for value in listed} == set(IDS), listed)
        page = admin.call("/schedules?page=1&pageSize=10")
        self.check("admin-page-total-two", page["total"] == 2 and {value["id"] for value in page["items"]} == set(IDS), page)
        for value in listed:
            self.check(value["id"] + "-registered-http-system-target", value.get("targetType") == "HTTP" and value.get("systemManaged") is True, value)
            self.check(value["id"] + "-daily-shanghai-0100", value.get("kind") == "CRON" and value.get("cron") in ("0 0 1 * * *", "0 1 * * *") and value.get("timeZone") == "Asia/Shanghai" and value.get("enabled") is True, value)
            admin.call("/schedules/" + value["id"], {"name": "不应生效", "enabled": False}, method="PUT", expected=(403, 409))
            admin.call("/schedules/" + value["id"], method="DELETE", expected=(403, 409))
            after = admin.call("/schedules/" + value["id"])
            self.check(value["id"] + "-immutable-enabled", after["name"] == value["name"] and after["enabled"] is True)
        self.check("employee-no-unpaged-system-list", rows(reader.call("/schedules")) == [])
        page = reader.call("/schedules?page=1&pageSize=10")
        self.check("employee-page-count-zero", page["total"] == 0 and page["items"] == [] and page.get("summary", {}).get("total", 0) == 0, page)
        for schedule_id in IDS:
            for suffix in ("", "/triggers", "/triggers?page=1&pageSize=10"):
                reader.call("/schedules/" + schedule_id + suffix, expected=(403, 404))
            reader.call("/schedules/" + schedule_id + "/trigger", {"clientRequestId": "employee-forbidden"}, expected=(403, 404))
        self.check("employee-detail-history-trigger-all-denied", True)
        for schedule_id in IDS:
            request = Request(self.environment.meta["baseUrl"] + "/internal/automation/attachment-migrations/" + schedule_id, method="POST")
            try:
                response = urlopen(request, timeout=15)
            except HTTPError as error:
                response = error
            with response:
                status = response.code
                self.save("internal-no-ticket-" + schedule_id + ".json", {"method": "POST", "path": "/internal/automation/attachment-migrations/" + schedule_id, "status": status})
            self.check(schedule_id + "-internal-no-ticket-denied", status == 403)

    def stable_round(self, admin, label):
        before_counts = self.sql_snapshot(label + "-before")
        before_docs = self.document_state(label + "-before")
        offset = len(self.fixture_requests())
        for schedule_id in IDS:
            self.fire(admin, schedule_id, label + "-" + schedule_id)
        after_counts = self.sql_snapshot(label + "-after")
        after_docs = self.document_state(label + "-after")
        activity = self.activity(offset, label)
        self.check(label + "-no-download-vector-model", all(activity[key] == 0 for key in ("downloads", "embedding", "vision", "vector")), activity)
        self.check(label + "-files-versions-jobs-unchanged", before_counts == after_counts and before_docs == after_docs,
                   {"beforeCounts": before_counts, "afterCounts": after_counts})

    def same_request(self, admin):
        for schedule_id in IDS:
            label = "same-request-" + schedule_id
            first = self.fire(admin, schedule_id, label, label)
            before = self.sql_snapshot(label + "-before")
            offset = len(self.fixture_requests())
            second = self.fire(admin, schedule_id, label + "-again", label)
            activity = self.activity(offset, label)
            self.check(label + "-same-trigger-no-work", first["id"] == second["id"] and all(value == 0 for value in activity.values()) and before == self.sql_snapshot(label + "-after"), activity)

    def rotated_global_url(self, admin):
        before_counts = self.sql_snapshot("global-url-rotation-before")
        before_docs = self.document_state("global-url-rotation-before")
        statement = "SELECT row_to_json(t) FROM (SELECT source_id,revision,source_path,file_id,document_id,source_version,job_id FROM kb_attachment_source_version WHERE source_kind='GLOBAL' AND external_id='102' ORDER BY source_id,revision) t;"
        before_sources = [json.loads(line) for line in self.environment.sql(statement, "global URL provenance before rotation").splitlines()]
        self.save("global-url-source-history-before.json", before_sources)
        self.control(globalUrlVersion=2)
        manifest = self.external(self.fixture + "/gims/rest/getLoadDocData?type=POLICY_DOCUMENT")
        self.save("global-rotated-url-manifest.json", manifest)
        self.check("global-one-download-address-rotated", sum("downloadAddressRotation=2" in item["fileUrl"] for item in manifest) == 1)
        offset = len(self.fixture_requests())
        result = self.fire(admin, IDS[0], "global-download-address-only-rotation")
        activity = self.activity(offset, "global-url-rotation")
        after_counts = self.sql_snapshot("global-url-rotation-after")
        after_sources = [json.loads(line) for line in self.environment.sql(statement, "global URL provenance after rotation").splitlines()]
        self.save("global-url-source-history-after.json", after_sources)
        expected_counts = {**before_counts, "kb_attachment_source_version": before_counts["kb_attachment_source_version"] + 1}
        baseline_receipt = json.loads((self.output / "trigger-different-request-id-repeat-system-investment-attachments.json").read_text())
        self.check("global-address-only-rotation-no-file-version-job-work", all(activity[key] == 0 for key in ("downloads", "embedding", "vision", "vector")) and expected_counts == after_counts and before_docs == self.document_state("global-url-rotation-after") and result["summary"] == baseline_receipt["summary"], {"activity": activity, "beforeCounts": before_counts, "afterCounts": after_counts})
        self.check("global-address-rotation-appends-one-provenance-keeps-old", bool(before_sources) and after_sources[:-1] == before_sources and after_sources[-1]["revision"] == before_sources[-1]["revision"] + 1 and "downloadAddressRotation=2" in after_sources[-1]["source_path"] and all(after_sources[-1][key] == before_sources[-1][key] for key in ("source_id", "file_id", "document_id", "source_version", "job_id")), after_sources)
        offset = len(self.fixture_requests())
        self.fire(admin, IDS[0], "global-same-rotated-address-repeat")
        repeated = self.activity(offset, "global-same-rotated-address-repeat")
        repeated_sources = [json.loads(line) for line in self.environment.sql(statement, "global URL provenance after unchanged repeat").splitlines()]
        self.check("same-rotated-global-address-no-new-provenance", after_counts == self.sql_snapshot("global-url-repeat-after") and after_sources == repeated_sources and all(repeated[key] == 0 for key in ("downloads", "embedding", "vision", "vector")), repeated)

    def changed_source(self, admin):
        before = self.document_state("real-change-before")
        offset = len(self.fixture_requests())
        self.control(projectVersion=2)
        self.fire(admin, IDS[0], "real-change-investment")
        self.documents(admin, self.targets(), wait=True)
        after = self.document_state("real-change-after")
        changed = [key for key, value in before.items() if value != after[key]]
        activity = self.activity(offset, "real-change")
        self.check("real-change-only-one-project-document", len(changed) == 1 and after[changed[0]]["source_version"] == before[changed[0]]["source_version"] + 1 and after[changed[0]]["file_id"] != before[changed[0]]["file_id"], changed)
        self.check("real-change-download-one-only", activity["downloads"] == 1 and activity["embedding"] > 0 and activity["vector"] > 0 and activity["vision"] == 0, activity)
        self.stable_round(admin, "after-change-repeat")

    def failed_existing_source(self, admin):
        self.control(mimsScenario="length", visionMode="length")
        self.fire(admin, IDS[1], "introduce-failed-existing", expected_status="FAILED")
        documents = self.documents(admin, self.targets(), wait=True)
        failed = [doc for values in documents.values() for doc in values if doc["status"] == "FAILED"]
        self.check("old-failed-document-created", len(failed) == 1, [{"id": doc["id"], "status": doc["status"], "name": doc["name"]} for doc in failed])
        before_counts = self.sql_snapshot("failed-repeat-before")
        before_docs = self.document_state("failed-repeat-before")
        self.control(visionMode="facts")
        offset = len(self.fixture_requests())
        self.fire(admin, IDS[1], "existing-failed-repeat")
        activity = self.activity(offset, "existing-failed-repeat")
        self.check("existing-failed-no-download-model-vector", all(activity[key] == 0 for key in ("downloads", "embedding", "vision", "vector")), activity)
        self.check("existing-failed-files-versions-jobs-stable", before_counts == self.sql_snapshot("failed-repeat-after") and before_docs == self.document_state("failed-repeat-after"))
        self.control(mimsScenario="default", visionMode="facts")

    def due_tick(self, admin):
        before_ids = {schedule_id: {row["id"] for row in rows(admin.call("/schedules/" + schedule_id + "/triggers"))} for schedule_id in IDS}
        offset = len(self.fixture_requests())
        before_counts = self.sql_snapshot("due-before")
        before_docs = self.document_state("due-before")
        self.environment.sql("UPDATE auto_schedule SET next_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id IN ('system-investment-attachments','system-metal-attachments');", "advance two isolated schedules to due")
        completed = {}
        deadline = time.monotonic() + 360
        while time.monotonic() < deadline and len(completed) < 2:
            for schedule_id in IDS:
                history = rows(admin.call("/schedules/" + schedule_id + "/triggers"))
                values = [value for value in history if value["id"] not in before_ids[schedule_id] and value.get("manual") is False]
                if values and values[0]["status"] not in ("CLAIMED", "RUNNING", "QUEUED"):
                    completed[schedule_id] = values
            if len(completed) < 2:
                time.sleep(0.3)
        self.save("scheduled-tick-history.json", completed)
        self.check("real-tick-two-automatic-success", len(completed) == 2 and all(len(values) == 1 and values[0]["status"] == "SUCCEEDED" for values in completed.values()), completed)
        next_times = {}
        for schedule_id in IDS:
            schedule = admin.call("/schedules/" + schedule_id)
            next_at = datetime.fromisoformat(schedule["nextAt"].replace("Z", "+00:00")).astimezone(ZoneInfo("Asia/Shanghai"))
            next_times[schedule_id] = next_at.isoformat()
            now = datetime.now(ZoneInfo("Asia/Shanghai"))
            expected = now.replace(hour=1, minute=0, second=0, microsecond=0)
            if expected <= now:
                expected += timedelta(days=1)
            self.check(schedule_id + "-next-cron-shanghai", next_at == expected, next_times[schedule_id])
        time.sleep(1.2)
        after = {schedule_id: [value for value in rows(admin.call("/schedules/" + schedule_id + "/triggers")) if value["id"] not in before_ids[schedule_id]] for schedule_id in IDS}
        self.check("repeated-ticks-one-trigger-per-due", all(len(value) == 1 for value in after.values()), after)
        activity = self.activity(offset, "scheduled-tick")
        self.check("scheduled-repeat-no-download-vector-model", all(activity[key] == 0 for key in ("downloads", "embedding", "vision", "vector")), activity)
        self.check("scheduled-repeat-files-versions-jobs-stable", before_counts == self.sql_snapshot("due-after") and before_docs == self.document_state("due-after"))

    def manual_due_overlap(self, admin):
        self.control(listDelayMs=1500)
        try:
            for schedule_id in IDS:
                before_ids = {row["id"] for row in rows(admin.call("/schedules/" + schedule_id + "/triggers"))}
                accepted = admin.call("/schedules/" + schedule_id + "/trigger", {"clientRequestId": "overlap-" + schedule_id})
                self.environment.sql("UPDATE auto_schedule SET next_at=CURRENT_TIMESTAMP-INTERVAL '1 second' WHERE id='" + schedule_id + "';", "advance own schedule while manual trigger is active")
                finished = self.wait_trigger(admin, schedule_id, accepted["id"], "overlap-manual-" + schedule_id)
                history = [row for row in rows(admin.call("/schedules/" + schedule_id + "/triggers")) if row["id"] not in before_ids]
                automatic = [row for row in history if row.get("manual") is False]
                self.save("overlap-" + schedule_id + ".json", history)
                self.check(schedule_id + "-manual-due-overlap-one-execution", finished["status"] == "SUCCEEDED" and len(history) == 2 and len(automatic) == 1 and automatic[0]["status"] == "SKIPPED_OVERLAP", history)
        finally:
            self.control(listDelayMs=0)

    def restart_idempotent(self, admin):
        before = {schedule_id: rows(admin.call("/schedules/" + schedule_id + "/triggers")) for schedule_id in IDS}
        models = self.model_state("before-plain-restart")
        counts = self.sql_snapshot("before-plain-restart")
        documents = self.document_state("before-plain-restart")
        self.environment.stop_app()
        self.environment.start()
        refreshed = self.client("admin")
        schedules = rows(refreshed.call("/schedules"))
        after = {schedule_id: rows(refreshed.call("/schedules/" + schedule_id + "/triggers")) for schedule_id in IDS}
        physical = self.environment.sql("SELECT id,count(*) FROM auto_schedule WHERE id IN ('system-investment-attachments','system-metal-attachments') GROUP BY id ORDER BY id;", "verify fixed schedule rows after third startup")
        self.save("startup-idempotency.json", {"beforeHistory": before, "afterHistory": after, "physicalRows": physical, "list": schedules})
        self.check("third-startup-two-fixed-rows-history-preserved", len(schedules) == 2 and {row["id"] for row in schedules} == set(IDS) and before == after and len(physical.splitlines()) == 2 and all(line.endswith("|1") for line in physical.splitlines()), physical)
        self.check("plain-restart-keeps-model-versions-and-source-state", models == self.model_state("after-plain-restart") and counts == self.sql_snapshot("after-plain-restart") and documents == self.document_state("after-plain-restart"))
        return refreshed

    def history_pagination(self, admin, reader):
        evidence = {}
        for schedule_id in IDS:
            history = rows(admin.call("/schedules/" + schedule_id + "/triggers"))
            page = admin.call("/schedules/" + schedule_id + "/triggers?page=1&pageSize=5")
            assert page["total"] == len(history) and len(page["items"]) == min(5, len(history))
            terminal = [row for row in history if row["status"] in ("SUCCEEDED", "FAILED")]
            assert terminal and all(row.get("summary") and row.get("startedAt") and row.get("finishedAt") and row["targetType"] == "HTTP" and not row.get("runId") for row in terminal)
            evidence[schedule_id] = {"total": len(history), "page": page, "terminalCount": len(terminal)}
        self.check("admin-http-history-pagination-and-terminal-fields", True, {key: {"total": value["total"], "terminalCount": value["terminalCount"]} for key, value in evidence.items()})
        reader_pages = []
        for query in ("?page=1&pageSize=10", "?page=1&pageSize=10&q=system"):
            page = reader.call("/schedules" + query)
            assert page["total"] == 0 and page["items"] == [] and all(value == 0 for value in page["summary"].values())
            reader_pages.append(page)
        self.check("employee-no-count-leak-after-populated-trigger-history", True, reader_pages)
        self.save("supplemental-history-pagination.json", {"admin": evidence, "employee": reader_pages})

    def file_configuration(self):
        config = json.loads((self.environment.trial / "application-pilot.yml").read_text())
        fields = config["platform"]["knowledge"]["attachment-automation"]
        self.check("file-connections-have-no-published-model-id-selection", set(fields) == {"embedding", "vision"}, {"configuredFields": sorted(fields), "publishedEmbeddingDecoys": len(self.state["decoyModelIds"])})
        self.environment.meta["explicitPolicy"] = True
        self.environment.save()
        try:
            self.environment.stop_app()
            self.environment.start()
            admin = self.client("admin")
            self.stable_round(admin, "legacy-explicit-policy")
            self.check("legacy-explicit-policy-still-supported", True, {"policyResourceId": self.state["policyResourceId"]})
            for field, schedule_id in (("embedding.*", IDS[0]), ("vision.*", IDS[1]), ("embedding.url", IDS[0]), ("vision.model", IDS[1])):
                self.environment.stop_app()
                self.environment.meta["missingConfig"] = field
                self.environment.save()
                log = self.environment.trial / "logs" / "app.log"
                offset = log.stat().st_size
                startup_failed = False
                result = {}
                try:
                    self.environment.start()
                except RuntimeError:
                    startup_failed = True
                if not startup_failed:
                    result = self.fire(self.client("admin"), schedule_id, "missing-config-" + field, expected_status="FAILED")
                config_item = "platform.knowledge.attachment-automation." + field.removesuffix(".*")
                new_log = log.read_bytes()[offset:].decode(errors="replace")
                evidence_text = new_log + json.dumps(result, ensure_ascii=False)
                section, name = field.split(".")
                group = "platform.knowledge.attachment-automation." + section
                identified = group in evidence_text or (section.upper() in evidence_text and name in evidence_text and "url" in evidence_text and "model" in evidence_text)
                expected_code = "ATTACHMENT_" + section.upper() + "_CONFIG_" + ("MISSING" if name == "*" else "INVALID")
                code = result.get("reason", result.get("errorCode"))
                self.check("missing-" + field + "-reports-config-item", identified and (startup_failed or code == expected_code), {"configItem": config_item, "startupRejected": startup_failed, "errorIdentifiesConnectionAndFields": identified, "errorCode": code, "expectedErrorCode": expected_code, "status": result.get("status")})
        finally:
            self.environment.meta.pop("missingConfig", None)
            self.environment.meta.pop("explicitPolicy", None)
            self.environment.save()
            self.environment.stop_app()
            self.environment.start()

    def run(self):
        admin, reader = self.client("admin"), self.client("reader")
        self.security(admin, reader)
        offset = len(self.fixture_requests())
        self.fire(admin, IDS[0], "initial-investment")
        investment_activity = self.activity(offset, "initial-investment")
        self.check("investment-only-correct-source", investment_activity["projectLists"] > 0 and investment_activity["globalLists"] > 0 and investment_activity["metalLists"] == 0, investment_activity)
        offset = len(self.fixture_requests())
        self.fire(admin, IDS[1], "initial-metal")
        metal_activity = self.activity(offset, "initial-metal")
        self.check("metal-only-correct-source", metal_activity["metalLists"] > 0 and metal_activity["projectLists"] == 0 and metal_activity["globalLists"] == 0, metal_activity)
        targets = self.targets()
        documents = self.documents(admin, targets, wait=True)
        self.check("first-indexed-document-count", sum(len(value) for value in documents.values()) == 13 and all(doc["status"] == "INDEXED" for values in documents.values() for doc in values), {key: len(value) for key, value in documents.items()})
        no_version = self.environment.sql("SELECT count(*) FROM kb_attachment_source s JOIN kb_attachment_source_version v ON v.source_id=s.id AND v.revision=s.current_revision WHERE v.source_kind='PROJECT' AND v.project_id='OV-A' AND v.stage_code=0 AND coalesce(v.source_updated_at,'')='';", "verify GIMS source without upstream version")
        self.check("gims-no-version-source-persisted", no_version == "1", {"project": "OV-A", "stage": 0, "noVersionSources": no_version})
        self.verify_vector_points(admin, targets, documents, "first-vector-readback")
        self.search_same_model(admin, "initial")
        self.connection_proof(admin, "initial")
        self.plaintext_absent(admin, "initial")
        self.manual_default_connections(admin)
        self.stable_round(admin, "different-request-id-repeat")
        self.same_request(admin)
        self.rotated_global_url(admin)
        self.changed_source(admin)
        self.failed_existing_source(admin)
        self.due_tick(admin)
        self.manual_due_overlap(admin)
        admin = self.restart_idempotent(admin)
        self.history_pagination(admin, self.client("reader"))
        admin = self.rotate_keys_idempotent(admin)
        self.file_configuration()
        self.plaintext_absent(self.client("admin"), "final")
        self.save("summary.json", {"checks": len(self.results), "failed": sum(item["status"] == "FAIL" for item in self.results), "scope": "synthetic upstream/models; real isolated application/PostgreSQL/Qdrant", "jarSha256": self.environment.meta["jarSha256"]})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("operation", choices=("prepare", "fixture", "restart-fixture", "apply-sql", "start", "provision", "auto-resources", "run", "stop-app", "cleanup"))
    parser.add_argument("--trial", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--qdrant-binary")
    parser.add_argument("--jar")
    parser.add_argument("--expected-jar-sha256")
    parser.add_argument("--sql")
    parser.add_argument("--port", type=int, default=0)
    args = parser.parse_args()
    if args.operation == "fixture":
        fixture(args.trial, args.port)
        return
    environment = Environment(args.trial, args.output)
    if args.operation == "prepare":
        assert args.qdrant_binary
        environment.prepare(args.qdrant_binary)
    elif args.operation == "start":
        environment.start(args.jar, args.expected_jar_sha256)
    elif args.operation == "provision":
        environment.provision()
    elif args.operation == "stop-app":
        environment.stop_app()
    elif args.operation == "restart-fixture":
        environment.restart_fixture()
    elif args.operation == "apply-sql":
        assert args.sql
        environment.apply_sql(args.sql)
    elif args.operation == "auto-resources":
        pilot = environment.pilot()
        pilot.file_configuration()
        pilot.save("summary.json", {"checks": len(pilot.results), "failed": sum(item["status"] == "FAIL" for item in pilot.results), "jarSha256": environment.meta["jarSha256"], "fileConnectionsRestored": True})
    elif args.operation == "cleanup":
        environment.cleanup()
    else:
        pilot = environment.pilot()
        try:
            pilot.run()
        except Exception as error:
            pilot.save("failure.json", {"type": type(error).__name__, "error": str(error), "traceback": traceback.format_exc()})
            raise


if __name__ == "__main__":
    main()
