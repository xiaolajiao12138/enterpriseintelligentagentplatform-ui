#!/usr/bin/env python3
"""加载当前构建的真实UsageService，以PG9.2.4独立合成记录验证额度边界和幂等结算。"""
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import zipfile


def main():
    """不启动Boot、不编译或重启服务，凭证仅进入隔离JShell进程环境。"""
    root = Path(__file__).resolve().parents[3]
    output = root / "evidence/acceptance/runtime/usage-policies"
    output.mkdir(parents=True, exist_ok=True)
    environment = dict(os.environ)
    for line in (root / "runtime/config/local.env").read_text().splitlines():
        parts = shlex.split(line, comments=True)
        if parts and parts[0] == "export":
            parts = parts[1:]
        if len(parts) == 1 and "=" in parts[0]:
            key, value = parts[0].split("=", 1)
            if key in ("NEWPLATFORM_DB_URL", "NEWPLATFORM_DB_USER", "NEWPLATFORM_DB_PASSWORD"):
                environment["USAGE_PROBE_DB_" + key.removeprefix("NEWPLATFORM_DB_")] = value
    if not all(environment.get("USAGE_PROBE_DB_" + key) for key in ("URL", "USER", "PASSWORD")):
        print("USAGE_POLICY_BLOCKED missing database configuration")
        return 2
    jar = root / "server/target/newplatform-server-1.0.0.jar"
    jar_hash = hashlib.sha256(jar.read_bytes()).hexdigest()
    support = output / "support"
    support.mkdir(exist_ok=True)
    with zipfile.ZipFile(jar) as archive:
        for entry in archive.infolist():
            if entry.filename.startswith("BOOT-INF/classes/") and entry.filename.endswith(".class"):
                target = support / entry.filename[len("BOOT-INF/classes/"):]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.read(entry))
    sources = [root / "server/src/main/java/com/shenzhenenergy/newplatform" / name for name in
               ("runtime/UsageService.java", "identity/IdentityService.java", "identity/Actor.java",
                "identity/ExecutionScope.java", "core/RecordStore.java", "core/persistence/RecordMapper.java")]
    sources += [root / "server/src/main/resources/mapper/core/RecordMapper.xml", Path(__file__).resolve(),
                Path(__file__).with_suffix(".jsh").resolve()]
    hashes = {str(path.relative_to(root)): hashlib.sha256(path.read_bytes()).hexdigest() for path in sources}
    dependencies = (root / "evidence/environment/dependencies.classpath").read_text().strip()
    command = ["/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home/bin/jshell",
               "--class-path", str(support) + os.pathsep + dependencies,
               "-R-Djava.util.prefs.userRoot=" + str(output / "preferences"), str(Path(__file__).with_suffix(".jsh").resolve())]
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=120)
    combined = result.stdout + result.stderr
    secret = environment["USAGE_PROBE_DB_PASSWORD"]
    if secret:
        combined = combined.replace(secret, "[REDACTED_SECRET]")
    (output / "probe.log").write_text(combined)
    matched = re.search(r"USAGE_POLICY_RESULT passed=(\d+) failed=(\d+)", combined)
    passed = len(re.findall(r"^PASS ", combined, re.M))
    failed = len(re.findall(r"^FAIL ", combined, re.M))
    unchanged = all(hashlib.sha256((root / path).read_bytes()).hexdigest() == value for path, value in hashes.items())
    unchanged = unchanged and hashlib.sha256(jar.read_bytes()).hexdigest() == jar_hash
    valid = (result.returncode == 0 and matched and int(matched[1]) == passed and int(matched[2]) == failed
             and passed >= 20 and failed == 0 and unchanged and "USAGE_POLICY_NO_RESERVED_REMAINS" in combined
             and not re.search(r"(?m)^Error:|\|  Error:|^错误:", combined))
    report = {"cwd": str(root), "command": command, "processExitCode": result.returncode,
              "wrapperExitCode": 0 if valid else 1, "checksPassed": passed, "checksFailed": failed,
              "sourceAndJarUnchanged": unchanged, "sourceSha256": hashes, "builtJarSha256": jar_hash,
              "databaseVersion": re.search(r"DATABASE_VERSION=([^\r\n]+)", combined).group(1) if "DATABASE_VERSION=" in combined else None,
              "namespace": re.search(r"NAMESPACE=([^\r\n]+)", combined).group(1) if "NAMESPACE=" in combined else None,
              "valid": bool(valid), "bootContextStarted": False, "schemaChanged": False,
              "modelProviderInvoked": False, "scope": "real built UsageService and real MyBatis/PostgreSQL; synthetic user/model/quotas only"}
    (output / "result.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    for line in combined.splitlines():
        if line.startswith(("PASS ", "FAIL ", "USAGE_POLICY_RESULT", "DATABASE_VERSION=", "NAMESPACE=", "USAGE_POLICY_NO_RESERVED")):
            print(line)
    print("USAGE_POLICY_WRAPPER_EXIT=" + ("0" if valid else "1"))
    return 0 if valid else 1


if __name__ == "__main__":
    sys.exit(main())
