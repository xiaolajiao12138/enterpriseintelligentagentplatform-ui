#!/usr/bin/env python3
"""准备或执行专用PG9.2.4关系模型回归；不启停服务，不加载业务worker。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile


def main():
    """默认只编译及检查脚本；显式execute时使用环境中的专用验证库凭证。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--database", help="主代理明确提供的专用验证库名")
    parser.add_argument("--schema", default="public")
    parser.add_argument("--java-home", default="/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home")
    parser.add_argument("--support-classes", help="现有应用编译产物；仅供未参与本次定向编译的依赖类型链接")
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[3]
    root = project.parent
    out = project / "evidence/relational/runtime-live"
    out.mkdir(parents=True, exist_ok=True)
    if not re.fullmatch(r"[a-z][a-z0-9_]{0,62}", args.schema):
        parser.error("schema must be an explicit PostgreSQL identifier")
    environment = dict(os.environ)
    if args.execute and (not args.database or not all(environment.get("RUNTIME_LIVE_DB_" + key) for key in ("URL", "USER", "PASSWORD"))):
        parser.error("execute requires --database and RUNTIME_LIVE_DB_URL/USER/PASSWORD")
    environment.update(RUNTIME_LIVE_EXECUTE=str(args.execute).lower(), RUNTIME_LIVE_EXPECT_DATABASE=args.database or "", RUNTIME_LIVE_SCHEMA=args.schema)
    # 只选择迁移上下文及本回归直接使用的生产类，不运行Maven或编译Controller/worker。
    base = project / "server/src/main/java/com/shenzhenenergy/newplatform"
    sources = sorted((base / "persistence").rglob("*.java"))
    sources += [base / name for name in (
        "core/ApiException.java", "core/RecordDocument.java", "core/Values.java",
        "identity/Actor.java", "identity/ExecutionScope.java", "identity/IdentityService.java",
        "runtime/UsageService.java", "runtime/PgAgentStateStore.java", "runtime/PgNativeBaseStore.java",
        "operations/AuditChainService.java", "migration/MigrationConfiguration.java",
        "migration/MigrationOptions.java", "migration/MigrationFailure.java", "migration/MigrationRows.java",
        "migration/MigrationMapper.java", "migration/LegacySourceMapper.java")]
    scripts = [Path(__file__).resolve(), Path(__file__).with_suffix(".jsh").resolve()]
    xmls = sorted((project / "server/src/main/resources/mapper").rglob("*.xml"))
    hashes = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in [*sources, *xmls, *scripts]}
    dependencies = (project / "evidence/environment/dependencies.classpath").read_text().strip()
    support = Path(args.support_classes).resolve() if args.support_classes else project / "server/target/classes"
    # 支撑类型只打包.class，避免target/classes中的旧Mapper XML与源码资源重复加载。
    support_jar = out / "support-classes.jar"
    with zipfile.ZipFile(support_jar, "w", compression=zipfile.ZIP_DEFLATED) as packaged:
        if support.is_dir():
            for path in sorted(support.rglob("*.class")):
                packaged.write(path, str(path.relative_to(support)))
        elif support.is_file() and zipfile.is_zipfile(support):
            with zipfile.ZipFile(support) as original:
                for name in sorted(original.namelist()):
                    if name.endswith(".class"):
                        packaged.writestr(name, original.read(name))
        else:
            parser.error("support-classes must be an existing compiled directory or jar")
    classes = out / "classes"
    classes.mkdir(exist_ok=True)
    classpath = os.pathsep.join((str(support_jar), dependencies))
    java = Path(args.java_home) / "bin"
    compile_command = [str(java / "javac"), "--release", "21", "-parameters", "-proc:none", "-implicit:none", "-encoding", "UTF-8", "-cp", classpath, "-d", str(classes), *map(str, sources)]
    compiled = subprocess.run(compile_command, cwd=root, capture_output=True, text=True)
    (out / "compile.log").write_text(compiled.stdout + compiled.stderr)
    support_hash = hashlib.sha256(support_jar.read_bytes()).hexdigest()
    compile_record = {"cwd": str(root), "command": compile_command, "exitCode": compiled.returncode, "sourceSha256": hashes,
                      "supportClassesSource": str(support), "supportJarSha256": support_hash,
                      "scope": "persistence and explicitly listed services only; no Boot, workers, Maven, DB or tests"}
    (out / "compile.json").write_text(json.dumps(compile_record, ensure_ascii=False, indent=2) + "\n")
    if compiled.returncode:
        print("RUNTIME_LIVE_COMPILE_FAILED see newplatform/evidence/relational/runtime-live/compile.log")
        return compiled.returncode
    temporary = out / "tmp"
    temporary.mkdir(exist_ok=True)
    command = [str(java / "jshell"), "--class-path", os.pathsep.join((str(classes), str(project / "server/src/main/resources"), classpath)),
               "-J-Djava.io.tmpdir=" + str(temporary), "-R-Djava.io.tmpdir=" + str(temporary),
               "-J-Djava.util.prefs.userRoot=" + str(out / "preferences"), "-R-Djava.util.prefs.userRoot=" + str(out / "preferences"), str(scripts[1])]
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=240)
    output = result.stdout + result.stderr
    # 原始输出只落本域证据；凭证和连接串始终替换，不向终端转发正文或异常SQL。
    for key in ("RUNTIME_LIVE_DB_PASSWORD", "RUNTIME_LIVE_DB_USER", "RUNTIME_LIVE_DB_URL"):
        secret = environment.get(key)
        if secret:
            output = output.replace(secret, "[REDACTED_SECRET]")
    (out / ("live.log" if args.execute else "prepare.log")).write_text(output)
    unchanged = all(hashlib.sha256((root / name).read_bytes()).hexdigest() == digest for name, digest in hashes.items())
    match = re.search(r"^RUNTIME_LIVE_RESULT passed=(\d+) failed=(\d+)$", output, re.M)
    checks = len(re.findall(r"^PASS RUNTIME_LIVE_", output, re.M))
    marker = bool(match and int(match[1]) == checks and int(match[2]) == 0 and checks >= 20) if args.execute else "RUNTIME_LIVE_PREPARED database=false" in output
    valid = bool(result.returncode == 0 and marker and unchanged and not re.search(r"RUNTIME_LIVE_FAILED|(?m:^\|  (?:Error:|错误:)|^FAIL RUNTIME_LIVE_)", output))
    record = {"cwd": str(root), "command": command, "processExitCode": result.returncode, "wrapperExitCode": 0 if valid else 1,
              "execute": args.execute, "databaseExpected": args.database, "schema": args.schema, "checksPassed": checks,
              "sourceUnchanged": unchanged, "sourceSha256": hashes, "valid": valid, "bootContextStarted": False,
              "businessWorkersLoaded": False, "syntheticRecordsRetained": args.execute,
              "supportJarSha256": support_hash, "mapperResourceRoot": str(project / "server/src/main/resources"),
              "coverageLimit": "WAITING_INPUT database re-read fields only; no RunService queue/model/tool execution"}
    (out / ("live-result.json" if args.execute else "prepare-result.json")).write_text(json.dumps(record, ensure_ascii=False, indent=2) + "\n")
    for line in output.splitlines():
        if line.startswith(("PASS RUNTIME_LIVE_", "FAIL RUNTIME_LIVE_", "RUNTIME_LIVE_RESULT", "RUNTIME_LIVE_PREPARED", "RUNTIME_LIVE_DATABASE", "RUNTIME_LIVE_NAMESPACE", "RUNTIME_LIVE_FAILED")):
            print(line)
    print("RUNTIME_LIVE_WRAPPER_EXIT=" + ("0" if valid else "1"))
    return 0 if valid else 1


if __name__ == "__main__":
    sys.exit(main())
