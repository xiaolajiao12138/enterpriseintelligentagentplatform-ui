#!/usr/bin/env python3
"""准备或执行身份、IAM、Key与Access真实PG9.2.4回归；默认不连接数据库。"""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys


def digest(path):
    """记录本次读取的生产源码、统一编译产物和验证入口版本。"""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    """仅显式execute时使用环境凭证，在独立验证库提交随机命名的合成数据。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--database", help="主代理提供的独立可写验证库名")
    parser.add_argument("--schema", default="public")
    parser.add_argument("--java-home", default="/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home")
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[3]
    root = project.parent
    out = project / "evidence/relational/identity-live"
    # 每次运行保留独立证据，不能覆盖此前离线准备或实库执行日志。
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
    run = out / (("live-" if args.execute else "prepare-") + stamp)
    run.mkdir(parents=True)
    if not re.fullmatch(r"[a-z][a-z0-9_]{0,62}", args.schema):
        parser.error("schema must be an explicit PostgreSQL identifier")
    environment = dict(os.environ)
    required = ["IDENTITY_LIVE_DB_" + key for key in ("URL", "USER", "PASSWORD")]
    if args.execute and (not args.database or not all(environment.get(key) for key in required)):
        parser.error("execute requires --database and IDENTITY_LIVE_DB_URL/USER/PASSWORD")
    environment.update(IDENTITY_LIVE_EXECUTE=str(args.execute).lower(),
                       IDENTITY_LIVE_EXPECT_DATABASE=args.database or "", IDENTITY_LIVE_SCHEMA=args.schema)
    target = project / "server/target/classes"
    dependency_file = project / "evidence/environment/dependencies.classpath"
    scripts = [Path(__file__).resolve(), Path(__file__).with_suffix(".jsh")]
    source = project / "server/src/main"
    files = sorted((source / "java").rglob("*.java"))
    files += sorted((source / "resources/mapper").rglob("*.xml"))
    files += sorted((project / "db/002_relational").rglob("*.sql"))
    files += sorted(target.rglob("*.class")) + sorted((target / "mapper").rglob("*.xml"))
    files += [*scripts, dependency_file]
    hashes = {str(path.relative_to(root)): digest(path) for path in files}
    dependencies = dependency_file.read_text().strip()
    entries = dependencies.split(os.pathsep)
    # 实库证据只接受统一server编译产物，拒绝旧领域替身和baseline回退。
    forbidden = ("contract-classes", "platform-baseline.jar", "/evidence/relational/")
    if not (target / "com/shenzhenenergy/newplatform/persistence/identity/IdentityData.class").is_file():
        raise RuntimeError("unified server/target/classes is required")
    if any(any(word in entry for word in forbidden) for entry in entries):
        raise RuntimeError("dependency classpath contains a verification overlay or baseline")
    mismatch = [str(path.relative_to(source / "resources")) for path in (source / "resources/mapper").rglob("*.xml")
                if not (target / path.relative_to(source / "resources")).is_file()
                or digest(path) != digest(target / path.relative_to(source / "resources"))]
    if mismatch:
        (run / "mapper-mismatch.json").write_text(json.dumps(mismatch, indent=2) + "\n")
        raise RuntimeError("compiled Mapper XML differs from production sources; unified rebuild required")
    classpath = os.pathsep.join((str(target), dependencies))
    temporary = run / "tmp"
    temporary.mkdir()
    command = [str(Path(args.java_home) / "bin/jshell"), "--class-path", classpath,
               "-J-Djava.io.tmpdir=" + str(temporary), "-R-Djava.io.tmpdir=" + str(temporary),
               "-J-Djava.util.prefs.userRoot=" + str(run / "preferences"),
               "-R-Djava.util.prefs.userRoot=" + str(run / "preferences"), str(scripts[1])]
    timed_out = False
    try:
        result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=300)
        output, process_exit = result.stdout + result.stderr, result.returncode
    except subprocess.TimeoutExpired as failure:
        timed_out = True
        output = "".join(value.decode() if isinstance(value, bytes) else value or "" for value in (failure.stdout, failure.stderr))
        output += "\nIDENTITY_LIVE_FAILED wrapperTimeout=true\n"
        process_exit = None
    for key in required:
        secret = environment.get(key)
        if secret:
            output = output.replace(secret, "[REDACTED_SECRET]")
    (run / "jshell.log").write_text(output)
    unchanged = all((root / name).is_file() and digest(root / name) == expected for name, expected in hashes.items())
    passes = re.findall(r"^PASS IDENTITY_LIVE_([A-Z0-9_]+)$", output, re.M)
    expected_checks = 40
    result_marker = re.findall(r"^IDENTITY_LIVE_RESULT passed=(\d+) failed=(\d+)$", output, re.M)
    marker = (result_marker == [(str(expected_checks), "0")] and len(passes) == expected_checks
              and len(set(passes)) == expected_checks) if args.execute else output.count("IDENTITY_LIVE_PREPARED database=false") == 1
    bad_output = bool(re.search(r"IDENTITY_LIVE_FAILED|(?m:^\|\s*(?:Error:|错误:)|^FAIL IDENTITY_LIVE_|^Exception |^java\..*Exception)", output))
    valid = bool(process_exit == 0 and not timed_out and unchanged and marker and not bad_output)
    record = {"cwd": str(root), "command": command, "processExitCode": process_exit,
              "wrapperExitCode": 0 if valid else 1, "execute": args.execute,
              "databaseConnectionAttempted": args.execute,
              "databaseIdentityVerified": "DATABASE_IDENTITY_PG924" in passes,
              "databaseExpected": args.database, "schema": args.schema,
              "checksPassed": len(passes), "expectedChecks": expected_checks if args.execute else 0,
              "valid": valid, "sourceAndBuildUnchanged": unchanged, "sourceAndBuildSha256": hashes,
              "classpathPolicy": "unified server/target/classes first, dependencies.classpath only",
              "bootStarted": False, "workersStarted": False, "ddlExecuted": False,
              "syntheticRecordsRetained": args.execute, "timedOut": timed_out,
              "limit": "offline preparation is not live database evidence" if not args.execute else "persistence and target IdentityService only; no HTTP/model invocation"}
    (run / "result.json").write_text(json.dumps(record, ensure_ascii=False, indent=2) + "\n")
    for line in output.splitlines():
        if line.startswith(("PASS IDENTITY_LIVE_", "FAIL IDENTITY_LIVE_", "IDENTITY_LIVE_RESULT",
                            "IDENTITY_LIVE_PREPARED", "IDENTITY_LIVE_NAMESPACE", "IDENTITY_LIVE_DATABASE", "IDENTITY_LIVE_FAILED")):
            print(line)
    print("IDENTITY_LIVE_EVIDENCE=" + str(run.relative_to(root)))
    print("IDENTITY_LIVE_WRAPPER_EXIT=" + ("0" if valid else "1"))
    return 0 if valid else 1


if __name__ == "__main__":
    sys.exit(main())
