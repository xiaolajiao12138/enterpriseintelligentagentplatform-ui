#!/usr/bin/env python3
"""隔离编译真实原生适配器，用精简MyBatis连接已授权PG9.2.4并拒绝JShell伪成功。"""
from pathlib import Path
import hashlib
import json
import os
import re
import shlex
import subprocess
import sys


def main():
    """只写独立UUID原生命名空间；凭证仅进子进程环境，不保存或打印。"""
    root = Path(__file__).resolve().parents[3]
    output = root / "evidence/acceptance/runtime/native-stores"
    output.mkdir(parents=True, exist_ok=True)
    environment = dict(os.environ)
    for line in (root / "runtime/config/local.env").read_text().splitlines():
        parts = shlex.split(line, comments=True)
        if parts and parts[0] == "export":
            parts = parts[1:]
        if len(parts) == 1 and "=" in parts[0]:
            key, value = parts[0].split("=", 1)
            if key in ("NEWPLATFORM_DB_URL", "NEWPLATFORM_DB_USER", "NEWPLATFORM_DB_PASSWORD"):
                environment["NATIVE_STORE_DB_" + key.removeprefix("NEWPLATFORM_DB_")] = value
    if not all(environment.get("NATIVE_STORE_DB_" + key) for key in ("URL", "USER", "PASSWORD")):
        print("RUNTIME_NATIVE_STORE_BLOCKED missing database configuration")
        return 2
    java = Path("/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin")
    dependencies = (root / "evidence/environment/dependencies.classpath").read_text().strip()
    source_paths = ["runtime/PgAgentStateStore.java", "runtime/PgNativeBaseStore.java", "core/RecordStore.java",
                    "core/RecordDocument.java", "core/ApiException.java", "core/persistence/RecordMapper.java", "core/persistence/RecordRow.java"]
    sources = [root / "server/src/main/java/com/shenzhenenergy/newplatform" / p for p in source_paths]
    mapper = root / "server/src/main/resources/mapper/core/RecordMapper.xml"
    scripts = [Path(__file__).resolve(), Path(__file__).with_suffix(".jsh").resolve()]
    hashes = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in [*sources, mapper, *scripts]}
    classes = output / "classes"
    classes.mkdir(exist_ok=True)
    compile_command = [str(java / "javac"), "--release", "21", "-proc:none", "-classpath", dependencies,
                       "-d", str(classes), *[str(p) for p in sources]]
    compiled = subprocess.run(compile_command, cwd=root, capture_output=True, text=True)
    (output / "compile.log").write_text(compiled.stdout + compiled.stderr)
    if compiled.returncode:
        print("RUNTIME_NATIVE_STORE_COMPILE_FAILED see evidence/acceptance/runtime/native-stores/compile.log")
        return compiled.returncode
    command = [str(java / "jshell"), "--class-path", str(classes) + os.pathsep + dependencies,
               "-R-Djava.util.prefs.userRoot=" + str(output / "preferences"), str(scripts[1])]
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=120)
    combined = result.stdout + result.stderr
    # 意外驱动诊断同样不能把密码写入产物。
    secret = environment["NATIVE_STORE_DB_PASSWORD"]
    combined = combined.replace(secret, "[REDACTED_SECRET]") if secret else combined
    (output / "probe.log").write_text(combined)
    matched = re.search(r"RUNTIME_NATIVE_STORE_RESULT passed=(\d+) failed=(\d+)", combined)
    passed = len(re.findall(r"^PASS ", combined, re.M))
    failed = len(re.findall(r"^FAIL ", combined, re.M))
    unchanged = all(hashlib.sha256((root / p).read_bytes()).hexdigest() == h for p, h in hashes.items())
    valid = (result.returncode == 0 and matched and int(matched[1]) == passed and int(matched[2]) == failed
             and passed == 30 and failed == 0 and unchanged and not re.search(r"(?m)^Error:|\|  Error:|^错误:", combined))
    report = {"cwd": str(root), "compileCommand": compile_command, "compileExitCode": compiled.returncode,
              "command": command, "processExitCode": result.returncode, "wrapperExitCode": 0 if valid else 1,
              "checksPassed": passed, "checksFailed": failed, "sourceUnchanged": unchanged, "sourceSha256": hashes,
              "databaseVersion": re.search(r"DATABASE_VERSION=([^\r\n]+)", combined).group(1) if "DATABASE_VERSION=" in combined else None,
              "namespace": re.search(r"NAMESPACE=([^\r\n]+)", combined).group(1) if "NAMESPACE=" in combined else None,
              "valid": bool(valid), "bootContextStarted": False}
    (output / "result.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    for line in combined.splitlines():
        if line.startswith(("PASS ", "FAIL ", "RUNTIME_NATIVE_STORE_RESULT", "DATABASE_VERSION=", "NAMESPACE=")):
            print(line)
    print("RUNTIME_NATIVE_STORE_WRAPPER_EXIT=" + ("0" if valid else "1"))
    return 0 if valid else 1


if __name__ == "__main__":
    sys.exit(main())
