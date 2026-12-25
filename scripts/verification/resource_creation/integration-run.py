#!/usr/bin/env python3
"""CONTINUE-INTEGRATION-01：只在本轮新建隔离环境运行，退出时回收自己创建的进程与容器。"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import time
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[3]
RUNTIME = ROOT / "runtime/creation-integration-01"
EVIDENCE = ROOT / "evidence/continuation-integration-01"
SNAPSHOT = RUNTIME / "snapshot"
SOURCE_BASELINE = EVIDENCE / "source-before.json"
VARIANT = "return"
JAVA_HOME = subprocess.check_output(["/usr/libexec/java_home", "-v", "21"], text=True).strip()
PROCESSES = []
COMMANDS = []
CONTAINER = ""


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n")


def run(label, command, cwd=ROOT, input_text=None, env=None, timeout=600, check=True):
    display = ' '.join(map(str, command))
    print(f"[{label}] {display if len(display) < 700 else display[:250] + ' ... [full command in commands.json]'}", flush=True)
    started = time.time()
    completed = subprocess.run(command, cwd=cwd, input=input_text, text=True, capture_output=True,
                               env=env, timeout=timeout)
    (EVIDENCE / f"{label}.log").write_text(completed.stdout + completed.stderr)
    COMMANDS.append(dict(label=label, command=list(map(str, command)), cwd=str(cwd),
                         exitCode=completed.returncode, elapsedSeconds=round(time.time() - started, 2)))
    write_json(EVIDENCE / "commands.json", COMMANDS)
    print(f"[{label}] exit={completed.returncode}", flush=True)
    if check and completed.returncode:
        raise RuntimeError(f"{label} failed; see its evidence log")
    return completed


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def production_hashes():
    paths = [ROOT / "server/pom.xml", ROOT / "web/package.json", ROOT / "web/package-lock.json"]
    for directory in ("server/src", "web/src", "db"):
        paths.extend(path for path in (ROOT / directory).rglob("*") if path.is_file())
    paths.extend((ROOT / "docs/对话式资源创建").glob("0[12]-*.md"))
    return {str(path.relative_to(ROOT)): hashlib.sha256(path.read_bytes()).hexdigest() for path in sorted(paths)}


def prepare():
    expected = {
        "docs/对话式资源创建/01-需求文档.md": "7d0e5feaba1aea7f2c5d05297202f3db882e3178a928f6efba4b4c61681c0946",
        "docs/对话式资源创建/02-实施计划.md": "37d257e8d82cb1a379878f96ede2fcfcc145932a80ef2f585d7333957227a60b",
        "server/src/main/java/com/shenzhenenergy/newplatform/runtime/CreationService.java": "04db60914059a9c4b4de07818fdf6f46b3dcea2ccc8c5ba1c3cb0214c05d599c",
        "server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunService.java": "51c8be612fcfb9217ea18d7c104e2f10a71f151466300042b6fc767a1b2e5d1e",
        "web/src/components/CreationPanel.vue": "a7c986b88bcc0e67c69e1728145e5fd33fb4af1d958364593327e30c1f659de7",
    }
    before = production_hashes()
    if VARIANT in ("dr03", "dr04"):
        expected.pop("server/src/main/java/com/shenzhenenergy/newplatform/runtime/CreationService.java")
        original = json.loads((ROOT / "evidence/continuation-integration-01/source-before.json").read_text())
        allowed = {"db/006_creation_interaction_relation.sql", "server/src/main/java/com/shenzhenenergy/newplatform/runtime/CreationService.java",
                   "server/src/main/java/com/shenzhenenergy/newplatform/persistence/runtime/RuntimeData.java",
                   "server/src/main/java/com/shenzhenenergy/newplatform/persistence/runtime/RuntimeRows.java",
                   "server/src/main/resources/mapper/runtime/RuntimeMapper.xml", "server/src/main/resources/mapper/runtime/CreationMapper.xml"}
        changes = {path: {"before": original.get(path), "after": before.get(path)} for path in set(original) | set(before) if original.get(path) != before.get(path)}
        write_json(EVIDENCE / "source-approved-delta.json", changes)
        if set(changes) != allowed:
            raise RuntimeError("DR03 snapshot differs outside the explicitly authorized five source files and new migration")
        if VARIANT == "dr04":
            previous = json.loads((ROOT / "evidence/continuation-integration-01/prepare-dr03/source-before.json").read_text())
            delta = {path: {"before": previous.get(path), "after": before.get(path)} for path in set(previous) | set(before) if previous.get(path) != before.get(path)}
            write_json(EVIDENCE / "source-dr04-delta.json", delta)
            if set(delta) != {"server/src/main/java/com/shenzhenenergy/newplatform/persistence/runtime/RuntimeData.java"}:
                raise RuntimeError("DR04 may change only the authorized RuntimeData snapshot")
    for path, digest in expected.items():
        if before.get(path) != digest:
            raise RuntimeError(f"Frozen source changed: {path}")
    write_json(EVIDENCE / "source-before.json", before)
    if not SNAPSHOT.exists():
        SNAPSHOT.mkdir(parents=True)
        for directory in ("server", "web", "db", "business-tools", "business-skills", "scripts"):
            shutil.copytree(ROOT / directory, SNAPSHOT / directory,
                            ignore=shutil.ignore_patterns("target", "node_modules", "dist", "__pycache__", ".env", "*.local.yml"))
        (SNAPSHOT / ".cache").mkdir()
        (SNAPSHOT / ".cache/m2").symlink_to(ROOT / ".cache/m2", target_is_directory=True)
        (SNAPSHOT / "web/node_modules").symlink_to(ROOT / "web/node_modules", target_is_directory=True)
    for path, digest in before.items():
        if path.startswith(("server/", "web/", "db/")):
            copied = SNAPSHOT / path
            if hashlib.sha256(copied.read_bytes()).hexdigest() != digest:
                raise RuntimeError(f"Snapshot does not match source: {path}")
    env = {**os.environ, "JAVA_HOME": JAVA_HOME, "PATH": JAVA_HOME + "/bin:" + os.environ["PATH"]}
    run("backend-build", ["mvn", "--offline", "--batch-mode", "--no-transfer-progress", "-f", "server/pom.xml",
                          f"-Dmaven.repo.local={ROOT}/.cache/m2", "-Dmaven.test.skip=true", "clean", "package"], SNAPSHOT, env=env)
    run("frontend-build", ["npm", "--prefix", "web", "run", "build"], SNAPSHOT, env=env)
    run("docker-version", ["docker", "version", "--format", "{{.Client.Version}} {{.Server.Version}}"])
    run("image", ["docker", "image", "inspect", "newplatform-pg924:9.2.4", "--format", "{{.Id}} {{.Architecture}}"])
    write_json(EVIDENCE / "source-after-prepare.json", production_hashes())


def sql(label, statement, check=True):
    return run(label, ["docker", "exec", "-i", CONTAINER, "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
                       "-U", "postgres", "-d", SETTINGS["database"]], input_text=statement, check=check)


def start(label, command, env, cwd=None):
    output = open(RUNTIME / f"{label}.log", "w")
    os.chmod(output.name, 0o600)
    process = subprocess.Popen(command, cwd=cwd or SNAPSHOT, env=env, stdout=output, stderr=subprocess.STDOUT)
    PROCESSES.append((label, process, output))
    print(f"[{label}] started owned pid={process.pid}", flush=True)
    return process


def wait_http(url, seconds=90):
    for attempt in range(seconds * 2):
        for label, process, _ in PROCESSES:
            if process.poll() is not None:
                raise RuntimeError(f"Owned process exited: {label}={process.returncode}")
        try:
            with urllib.request.urlopen(url, timeout=2) as response:
                if response.status == 200:
                    return
        except (OSError, urllib.error.URLError):
            time.sleep(0.5)
    raise RuntimeError(f"Not ready: {url}")


def backend(env, label):
    jar = SNAPSHOT / "server/target/newplatform-server-1.0.0.jar"
    expected = json.loads(SOURCE_BASELINE.read_text())
    packaged = {}
    with zipfile.ZipFile(jar) as archive:
        for relative in ("mapper/runtime/RuntimeMapper.xml", "mapper/runtime/CreationMapper.xml"):
            digest = hashlib.sha256(archive.read("BOOT-INF/classes/" + relative)).hexdigest()
            assert digest == expected["server/src/main/resources/" + relative], f"Packaged mapper differs from frozen snapshot: {relative}"
            packaged[relative] = digest
        for relative in ("runtime/CreationService.class", "persistence/runtime/RuntimeData.class", "persistence/runtime/RuntimeRows$InteractionRow.class"):
            entry = "com/shenzhenenergy/newplatform/" + relative
            digest = hashlib.sha256(archive.read("BOOT-INF/classes/" + entry)).hexdigest()
            assert digest == hashlib.sha256((SNAPSHOT / "server/target/classes" / entry).read_bytes()).hexdigest(), f"Packaged class differs from build output: {relative}"
            packaged[relative] = digest
    receipt = dict(snapshot=str(SNAPSHOT), jar=str(jar), jarSha256=hashlib.sha256(jar.read_bytes()).hexdigest(), packaged=packaged)
    first_receipt = EVIDENCE / "backend-1-provenance.json"
    if label != "backend-1":
        assert receipt == {key: value for key, value in json.loads(first_receipt.read_text()).items() if key in receipt}, "Restart must use the identical verified artifact"
    process = start(label, [str(Path(JAVA_HOME) / "bin/java"), "-jar", str(jar)], env, SNAPSHOT)
    wait_http(f"http://127.0.0.1:{SETTINGS['backendPort']}/api/health")
    observed = subprocess.check_output(["lsof", "-a", "-p", str(process.pid), "-d", "cwd", "-Fn"], text=True)
    assert "n" + str(SNAPSHOT) in observed.splitlines(), "Actual child cwd must be the selected frozen snapshot"
    receipt.update(pid=process.pid, actualCwd=observed.strip(), command=subprocess.check_output(["ps", "-p", str(process.pid), "-o", "command="], text=True).strip())
    write_json(EVIDENCE / f"{label}-provenance.json", receipt)
    return process


def integration(environment_only=False, relation_only=False):
    global CONTAINER, SETTINGS
    suffix = secrets.token_hex(4)
    for filename in ("fixtures.json", "restart-state.json", "provider-requests.jsonl", "provider.log", "backend-1.log", "backend-2.log", "frontend.log"):
        path = RUNTIME / filename
        if path.exists():
            path.unlink()
    CONTAINER = "creation-integration-" + suffix
    SETTINGS = dict(container=CONTAINER, database="creation_integration_" + suffix,
                    dbPort=port(), backendPort=port(), frontendPort=port(), providerPort=port())
    if len({SETTINGS[key] for key in ("dbPort", "backendPort", "frontendPort", "providerPort")}) != 4:
        raise RuntimeError("Port allocation collided; rerun before creating any service")
    write_json(RUNTIME / "settings.json", SETTINGS)
    write_json(EVIDENCE / "isolation.json", {**SETTINGS, "host": "127.0.0.1", "schema": "newplatform",
               "image": "newplatform-pg924:9.2.4", "existingPortsNotTouched": [18080, 15173],
               "scope": "new disposable DB only; synthetic material; controlled local provider; no paid calls"})
    password = secrets.token_urlsafe(32)
    master = base64.b64encode(secrets.token_bytes(32)).decode()
    credential_path = RUNTIME / "credentials.env"
    credential_path.write_text(f"POSTGRES_PASSWORD={password}\n")
    credential_path.chmod(0o600)
    run("container-create", ["docker", "run", "-d", "--name", CONTAINER, "--label", "creation-integration=01",
                            "--env-file", str(credential_path), "-p", f"127.0.0.1:{SETTINGS['dbPort']}:5432", "newplatform-pg924:9.2.4"])
    run("container-bindings", ["docker", "inspect", CONTAINER, "--format", "{{json .NetworkSettings.Ports}} {{json .Mounts}}"])
    for attempt in range(60):
        ready = subprocess.run(["docker", "exec", CONTAINER, "psql", "-X", "-qAt", "-U", "postgres", "-d", "postgres", "-c", "SELECT 1"], capture_output=True)
        if ready.returncode == 0:
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("New PostgreSQL container not ready")
    gateway = run("container-gateway", ["docker", "inspect", CONTAINER, "--format", "{{range .NetworkSettings.Networks}}{{.Gateway}}{{end}}"]).stdout.strip()
    run("isolated-pg-hba", ["docker", "exec", CONTAINER, "sh", "-c", f'printf "\\nhost all postgres {gateway}/32 md5\\n" >> "$PGDATA/pg_hba.conf"'])
    run("isolated-pg-reload", ["docker", "exec", CONTAINER, "psql", "-X", "-qAt", "-U", "postgres", "-d", "postgres", "-c", "SELECT pg_reload_conf()"])
    run("database-create", ["docker", "exec", CONTAINER, "createdb", "-U", "postgres", SETTINGS["database"]])
    sql("database-empty-precheck", "SELECT current_database(),current_user,version(); SELECT count(*) FROM information_schema.tables WHERE table_schema NOT IN ('pg_catalog','information_schema');")
    files = sorted((SNAPSHOT / "db/002_relational/create").glob("*.sql")) + sorted((SNAPSHOT / "db/002_relational/constraints").glob("*.sql")) + [SNAPSHOT / "db/005_conversational_creation.sql"]
    if VARIANT in ("dr03", "dr04") and not relation_only:
        files.append(SNAPSHOT / "db/006_creation_interaction_relation.sql")
    write_json(EVIDENCE / "ddl-manifest.json", [{"file": str(path.relative_to(SNAPSHOT)), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()} for path in files])
    ddl = "BEGIN; CREATE SCHEMA newplatform; SET LOCAL search_path TO newplatform;\n" + "\n".join(path.read_text() for path in files) + "\nCOMMIT;"
    sql("ddl-apply", ddl)
    sql("ddl-postcheck", "SET search_path TO newplatform; SELECT current_database(),current_schema(); SELECT count(*) FROM information_schema.tables WHERE table_schema='newplatform'; SELECT conname,contype FROM pg_constraint WHERE conrelid IN ('runtime_creation_proposal'::regclass,'runtime_creation_step'::regclass) ORDER BY conname;")
    if relation_only:
        if VARIANT in ("dr03", "dr04"):
            sql("upgrade-legacy-seed", (ROOT / "scripts/verification/resource_creation/integration-legacy.sql").read_text())
            legacy_hash_sql = "SET search_path TO newplatform; SELECT md5(ROW(id,owner_principal_id,run_id,node_id,interaction_status,prompt_text,row_version,status_cd,created_at,updated_at)::text) FROM runtime_interaction WHERE id='upgrade-interaction';"
            legacy_before = sql("upgrade-legacy-before-hash", legacy_hash_sql).stdout.strip()
            sql("upgrade-006", "BEGIN; SET LOCAL search_path TO newplatform;\n" + (SNAPSHOT / "db/006_creation_interaction_relation.sql").read_text() + "\nCOMMIT;")
            legacy = sql("upgrade-legacy-preserved", "SET search_path TO newplatform; SELECT id,node_id,interaction_kind,interaction_status,row_version,prompt_text FROM runtime_interaction WHERE id='upgrade-interaction';").stdout.strip()
            assert legacy == "upgrade-interaction|legacy-human|WORKFLOW|WAITING|1|原始工作流等待文本", legacy
            assert legacy_before == sql("upgrade-legacy-after-hash", legacy_hash_sql).stdout.strip()
        sql("relation-regression", (ROOT / "scripts/verification/resource_creation/integration-relation.sql").read_text())
        return
    if VARIANT in ("dr03", "dr04"):
        sql("relation-regression", (ROOT / "scripts/verification/resource_creation/integration-relation.sql").read_text())
    env = {**os.environ, "JAVA_HOME": JAVA_HOME, "NEWPLATFORM_DATA_DIR": str(RUNTIME / "app-data"),
           "PYTHONDONTWRITEBYTECODE": "1",
           "POSTGRES_USER": "postgres", "POSTGRES_PASSWORD": password,
           "NEWPLATFORM_DB_URL": f"jdbc:postgresql://127.0.0.1:{SETTINGS['dbPort']}/{SETTINGS['database']}?currentSchema=newplatform",
           "NEWPLATFORM_PORT": str(SETTINGS["backendPort"]), "NEWPLATFORM_BIND_ADDRESS": "127.0.0.1",
           "NEWPLATFORM_IDENTITY_MODE": "mock", "NEWPLATFORM_FILES_BACKEND": "database",
           "NEWPLATFORM_MEMORY_QDRANT_URL": f"http://127.0.0.1:{SETTINGS['providerPort']}/not-qdrant",
           "NEWPLATFORM_KNOWLEDGE_QDRANT_URL": f"http://127.0.0.1:{SETTINGS['providerPort']}/not-qdrant",
           "SPRING_APPLICATION_JSON": json.dumps({"platform": {"credentials": {"encryption-key": master}}})}
    private = RUNTIME / "backend-environment.json"
    write_json(private, {key: value for key, value in env.items() if key.startswith(("POSTGRES_", "NEWPLATFORM_", "SPRING_"))})
    private.chmod(0o600)
    start("provider", [sys.executable, str(ROOT / "scripts/verification/resource_creation/integration-provider.py"), str(RUNTIME)], env)
    wait_http(f"http://127.0.0.1:{SETTINGS['providerPort']}/health")
    first_backend = backend(env, "backend-1")
    start("frontend", ["node", "node_modules/vite/bin/vite.js", "--host", "127.0.0.1", "--port", str(SETTINGS["frontendPort"]), "--strictPort"], env, SNAPSHOT / "web")
    wait_http(f"http://127.0.0.1:{SETTINGS['frontendPort']}/")
    if environment_only:
        with urllib.request.urlopen(f"http://127.0.0.1:{SETTINGS['backendPort']}/api/health") as response:
            write_json(EVIDENCE / "health.json", json.load(response))
        return
    http_result = run("http-sql", [sys.executable, str(ROOT / "scripts/verification/resource_creation/integration-http.py"), str(RUNTIME), str(EVIDENCE)], env=env, timeout=480, check=False)
    if not (RUNTIME / "fixtures.json").exists():
        raise RuntimeError("Fixture setup failed; remaining dependent checks cannot run")
    summary = json.loads((EVIDENCE / "http-summary.json").read_text())
    probe_run = next(result["details"]["runId"] for result in summary["results"] if result["case"].startswith("I-11-") and result["status"] == "PASS")
    dependencies = (RUNTIME / "snapshot-dr03/evidence/resource-creation/dev-handoff-01/dependencies.classpath").read_text().strip()
    classes = EVIDENCE / "lock-probe-classes"
    classes.mkdir()
    classpath = str(SNAPSHOT / "server/target/classes") + ":" + dependencies
    run("lock-probe-compile", [str(Path(JAVA_HOME) / "bin/javac"), "-encoding", "UTF-8", "--release", "21", "-cp", classpath, "-d", str(classes), str(ROOT / "scripts/verification/resource_creation/integration-lock-probe.java")], env=env)
    lock_result = run("lock-order-probe", [str(Path(JAVA_HOME) / "bin/java"), "-cp", str(classes) + ":" + classpath, "com.shenzhenenergy.newplatform.persistence.runtime.IntegrationLockProbe", probe_run, str(EVIDENCE / "lock-order-result.json")], env=env, timeout=75, check=False)
    restart_prepare = run("restart-prepare", [sys.executable, str(ROOT / "scripts/verification/resource_creation/integration-restart.py"), str(RUNTIME), str(EVIDENCE), "prepare"], env=env, check=False)
    restart_result = restart_prepare
    if restart_prepare.returncode == 0:
        first_backend.kill()
        first_backend.wait(timeout=15)
        write_json(EVIDENCE / "owned-backend-crash.json", dict(pid=first_backend.pid, returnCode=first_backend.returncode, signal="SIGKILL", scope="only process created by this harness"))
        for item in list(PROCESSES):
            if item[1] == first_backend:
                item[2].close()
                PROCESSES.remove(item)
        backend(env, "backend-2")
        restart_result = run("restart-verify", [sys.executable, str(ROOT / "scripts/verification/resource_creation/integration-restart.py"), str(RUNTIME), str(EVIDENCE), "verify"], env=env, check=False)
    else:
        write_json(EVIDENCE / "restart-results.json", dict(status="BLOCKED", reason="Could not obtain WAITING_INPUT prerequisite; see real HTTP/SQL failure; no Java crash performed"))
    browser_result = run("browser", ["node", str(ROOT / "scripts/verification/resource_creation/integration-browser.mjs"), str(RUNTIME), str(EVIDENCE)], env=env, timeout=150, check=False)
    sql("final-domain-counts", "SET search_path TO newplatform; SELECT resource_type,lifecycle_status,count(*) FROM asset_resource GROUP BY 1,2 ORDER BY 1,2; SELECT run_status,count(*) FROM runtime_run GROUP BY 1 ORDER BY 1; SELECT step_status,count(*) FROM runtime_creation_step GROUP BY 1 ORDER BY 1;")
    if any(completed.returncode for completed in (http_result, lock_result, restart_result, browser_result)):
        raise RuntimeError("One or more integration checks failed; inspect per-case evidence")


def cleanup():
    results = []
    for label, process, output in reversed(PROCESSES):
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=25)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=10)
        output.close()
        results.append(dict(label=label, pid=process.pid, returnCode=process.returncode, stillRunning=process.poll() is None))
    if CONTAINER:
        run("container-log", ["docker", "logs", CONTAINER], check=False)
        completed = run("container-remove", ["docker", "rm", "-f", "-v", CONTAINER], check=False)
        results.append(dict(container=CONTAINER, removed=completed.returncode == 0))
    if CONTAINER:
        closed = {}
        for key in ("dbPort", "backendPort", "frontendPort", "providerPort"):
            with socket.socket() as connection:
                connection.settimeout(1)
                closed[key] = connection.connect_ex(("127.0.0.1", SETTINGS[key])) != 0
        write_json(EVIDENCE / "ports-closed.json", closed)
    write_json(EVIDENCE / "cleanup.json", results)
    private_values = []
    environment_path = RUNTIME / "backend-environment.json"
    if environment_path.exists():
        environment = json.loads(environment_path.read_text())
        private_values.append(environment.get("POSTGRES_PASSWORD", ""))
        configured = json.loads(environment.get("SPRING_APPLICATION_JSON", "{}"))
        private_values.append(configured.get("platform", {}).get("credentials", {}).get("encryption-key", ""))
    for filename in ("provider.log", "backend-1.log", "backend-2.log", "frontend.log"):
        path = RUNTIME / filename
        if path.exists():
            text = path.read_text(errors="replace")
            for value in private_values:
                if value:
                    text = text.replace(value, "[REDACTED]")
            (EVIDENCE / filename).write_text(text)
    for filename in ("backend-environment.json", "credentials.env"):
        path = RUNTIME / filename
        if path.exists():
            path.unlink()
    write_json(EVIDENCE / "private-cleanup.json", {name: not (RUNTIME / name).exists() for name in ("backend-environment.json", "credentials.env")})
    after = production_hashes()
    write_json(EVIDENCE / "source-after.json", after)
    before_path = SOURCE_BASELINE
    if before_path.exists():
        write_json(EVIDENCE / "source-integrity.json", dict(unchanged=after == json.loads(before_path.read_text()), files=len(after)))


def main():
    global EVIDENCE, COMMANDS, SNAPSHOT, SOURCE_BASELINE, VARIANT
    parser = argparse.ArgumentParser()
    parser.add_argument("phase", choices=["prepare", "environment", "relation", "run"])
    parser.add_argument("--review-release", default="")
    parser.add_argument("--fixture-release", default="")
    parser.add_argument("--attempt", default="run-01")
    parser.add_argument("--variant", choices=["return", "dr03", "dr04"], default="return")
    args = parser.parse_args()
    VARIANT = args.variant
    if VARIANT in ("dr03", "dr04"):
        SNAPSHOT = RUNTIME / ("snapshot-" + VARIANT)
        SOURCE_BASELINE = EVIDENCE / ("prepare-" + VARIANT) / "source-before.json"
        if args.phase == "prepare":
            EVIDENCE = EVIDENCE / ("prepare-" + VARIANT)
    RUNTIME.mkdir(parents=True, exist_ok=True)
    RUNTIME.chmod(0o700)
    EVIDENCE.mkdir(parents=True, exist_ok=True)
    try:
        if args.phase == "prepare":
            prepare()
        else:
            if not args.review_release or (args.phase == "run" and not args.fixture_release):
                raise RuntimeError("run requires review release and explicit two-published-fixture release; prepare is safe without them")
            before = json.loads(SOURCE_BASELINE.read_text())
            if production_hashes() != before:
                raise RuntimeError("Source changed after preparation; do not use old build")
            EVIDENCE = EVIDENCE / args.attempt
            if EVIDENCE.exists():
                raise RuntimeError("Evidence attempt already exists; choose a new name, do not overwrite")
            EVIDENCE.mkdir()
            write_json(EVIDENCE / "review-release.json", dict(reference=args.review_release, fixtureReference=args.fixture_release))
            integration(args.phase == "environment", args.phase == "relation")
    finally:
        cleanup()


if __name__ == "__main__":
    main()
