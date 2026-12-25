#!/usr/bin/env python3
"""隔离编译保留服务，用真实PG9.2.4合成UUID记录验证只读副本归档并恢复策略。"""
from pathlib import Path
import hashlib
import json
import os
import re
import shlex
import subprocess
import sys
import zipfile


def main():
    """不启动Boot或修改共享target，凭证只进入JShell子进程环境。"""
    root = Path(__file__).resolve().parents[3]
    output = root / "evidence/acceptance/retention"
    output.mkdir(parents=True, exist_ok=True)
    environment = dict(os.environ)
    for line in (root / "runtime/config/local.env").read_text().splitlines():
        parts = shlex.split(line, comments=True)
        if parts and parts[0] == "export":
            parts = parts[1:]
        if len(parts) == 1 and "=" in parts[0]:
            key, value = parts[0].split("=", 1)
            if key in ("NEWPLATFORM_DB_URL", "NEWPLATFORM_DB_USER", "NEWPLATFORM_DB_PASSWORD"):
                environment["RETENTION_PROBE_DB_" + key.removeprefix("NEWPLATFORM_DB_")] = value
    if not all(environment.get("RETENTION_PROBE_DB_" + key) for key in ("URL", "USER", "PASSWORD")):
        print("RETENTION_BLOCKED missing database configuration")
        return 2
    support = output / "support"
    support.mkdir(exist_ok=True)
    with zipfile.ZipFile(root / "server/target/newplatform-server-1.0.0.jar") as archive:
        for entry in archive.infolist():
            if entry.filename.startswith("BOOT-INF/classes/") and entry.filename.endswith(".class"):
                target = support / entry.filename[len("BOOT-INF/classes/"):]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.read(entry))
    java = Path("/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin")
    deps = (root / "evidence/environment/dependencies.classpath").read_text().strip()
    classes = output / "classes"
    classes.mkdir(exist_ok=True)
    sources = sorted((root / "server/src/main/java/com/shenzhenenergy/newplatform/operations").glob("*.java"))
    sources += [root / "server/src/main/java/com/shenzhenenergy/newplatform" / name for name in
                ("core/RecordStore.java", "core/RecordDocument.java", "core/ApiException.java", "core/Values.java", "core/persistence/RecordMapper.java", "core/persistence/RecordRow.java", "identity/Actor.java")]
    mapper = root / "server/src/main/resources/mapper/core/RecordMapper.xml"
    scripts = [Path(__file__).resolve(), Path(__file__).with_suffix(".jsh").resolve()]
    hashes = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in [*sources, mapper, *scripts]}
    cp = str(support) + os.pathsep + deps
    compile_command = [str(java / "javac"), "--release", "21", "-proc:none", "-classpath", cp, "-d", str(classes), *[str(p) for p in sources]]
    compiled = subprocess.run(compile_command, cwd=root, capture_output=True, text=True)
    (output / "compile.log").write_text(compiled.stdout + compiled.stderr)
    if compiled.returncode:
        print("RETENTION_COMPILE_FAILED see evidence/acceptance/retention/compile.log")
        return compiled.returncode
    environment["RETENTION_PROBE_OUTPUT"] = str(output)
    command = [str(java / "jshell"), "--class-path", str(classes) + os.pathsep + cp,
               "-R-Djava.util.prefs.userRoot=" + str(output / "preferences"), str(scripts[1])]
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=240)
    combined = result.stdout + result.stderr
    secret = environment["RETENTION_PROBE_DB_PASSWORD"]
    if secret:
        combined = combined.replace(secret, "[REDACTED_SECRET]")
    (output / "probe.log").write_text(combined)
    matched = re.search(r"RETENTION_RESULT passed=(\d+) failed=(\d+)", combined)
    passed = len(re.findall(r"^PASS ", combined, re.M))
    failed = len(re.findall(r"^FAIL ", combined, re.M))
    unchanged = all(hashlib.sha256((root / name).read_bytes()).hexdigest() == value for name, value in hashes.items())
    valid = (result.returncode == 0 and matched and int(matched[1]) == passed and int(matched[2]) == failed
             and passed >= 24 and failed == 0 and unchanged and "RETENTION_POLICY_RESTORED_ZERO" in combined
             and not re.search(r"(?m)^Error:|\|  Error:|^错误:", combined))
    record = {"cwd": str(root), "compileCommand": compile_command, "compileExitCode": compiled.returncode,
              "command": command, "processExitCode": result.returncode, "wrapperExitCode": 0 if valid else 1,
              "checksPassed": passed, "checksFailed": failed, "sourceUnchanged": unchanged, "sourceSha256": hashes,
              "valid": bool(valid), "bootContextStarted": False, "originalDataRetained": True,
              "databaseVersion": re.search(r"DATABASE_VERSION=([^\r\n]+)", combined).group(1) if "DATABASE_VERSION=" in combined else None,
              "namespace": re.search(r"NAMESPACE=([^\r\n]+)", combined).group(1) if "NAMESPACE=" in combined else None}
    (output / "result.json").write_text(json.dumps(record, ensure_ascii=False, indent=2) + "\n")
    for line in combined.splitlines():
        if line.startswith(("PASS ", "FAIL ", "RETENTION_RESULT", "RETENTION_POLICY_RESTORED", "DATABASE_VERSION=", "NAMESPACE=")):
            print(line)
    print("RETENTION_WRAPPER_EXIT=" + ("0" if valid else "1"))
    return 0 if valid else 1


if __name__ == "__main__":
    sys.exit(main())
