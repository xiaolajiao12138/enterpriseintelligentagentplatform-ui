#!/usr/bin/env python3
"""准备或执行文件/记忆真实MyBatis回归；默认不连接数据库，不启动应用或调度。"""
from pathlib import Path
import argparse
import datetime
import hashlib
import json
import os
import re
import subprocess
from urllib.parse import urlparse


def main():
    """显式execute和database/schema共同限定实库执行；凭证仅由环境传入。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--database")
    parser.add_argument("--schema")
    parser.add_argument("--java-home", default="/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home")
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[3]
    root = project.parent
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S_%fZ")
    out = project / "evidence/relational/files-memory-live" / stamp
    out.mkdir(parents=True)
    environment = dict(os.environ)
    if args.execute:
        if not all(args.__dict__.get(key) and re.fullmatch(r"[a-z][a-z0-9_]{0,62}", args.__dict__[key]) for key in ("database", "schema")):
            parser.error("execute requires explicit --database and --schema identifiers")
        if not all(environment.get("FILES_MEMORY_LIVE_DB_" + key) for key in ("URL", "USER", "PASSWORD")):
            parser.error("execute requires FILES_MEMORY_LIVE_DB_URL/USER/PASSWORD")
        url = environment["FILES_MEMORY_LIVE_DB_URL"]
        endpoint = urlparse(url[5:]) if url.startswith("jdbc:") else None
        if (endpoint is None or endpoint.scheme != "postgresql" or endpoint.path != "/" + args.database
                or not endpoint.hostname or endpoint.username or endpoint.password or endpoint.fragment or endpoint.query):
            parser.error("DB_URL must be a credential-free PostgreSQL JDBC URL for the explicit database without query overrides")
    environment.update(FILES_MEMORY_LIVE_EXECUTE=str(args.execute).lower(),
                       FILES_MEMORY_LIVE_EXPECT_DATABASE=args.database or "",
                       FILES_MEMORY_LIVE_SCHEMA=args.schema or "",
                       FILES_MEMORY_LIVE_OUTPUT=str(out))
    classes = project / "server/target/classes"
    dependencies_path = project / "evidence/environment/dependencies.classpath"
    dependencies = dependencies_path.read_text().strip()
    # Maven已把XML复制到target/classes；重复加入源码资源会让classpath*再次解析同一namespace。
    # 执行前核对编译资源与冻结源码一致，实际classpath只保留这一份Mapper资源。
    mapper_sources = sorted((project / "server/src/main/resources/mapper").rglob("*.xml"))
    mapper_artifacts = [classes / path.relative_to(project / "server/src/main/resources") for path in mapper_sources]
    if not mapper_sources or any(not artifact.is_file() or source.read_bytes() != artifact.read_bytes()
                                 for source, artifact in zip(mapper_sources, mapper_artifacts)):
        parser.error("compiled Mapper XML must match current source resources; rebuild before running")
    classpath = os.pathsep.join((str(classes), dependencies))
    script = Path(__file__).with_suffix(".jsh")
    # 仅链接最新target/classes和现有依赖；不编译生产源码，不使用旧baseline或替身持久化。
    sources = [*list((project / "server/src/main/java/com/shenzhenenergy/newplatform/persistence").rglob("*.java")),
               *[project / "server/src/main/java/com/shenzhenenergy/newplatform/knowledge" / name
                 for name in ("FileService.java", "PersonalFileCatalog.java", "MemoryService.java")],
               *mapper_sources, Path(__file__), script]
    artifacts = sorted([*classes.rglob("*.class"), *mapper_artifacts])
    hashes = {str(path.relative_to(root)): hashlib.sha256(path.read_bytes()).hexdigest() for path in [*sources, *artifacts]}
    temporary = out / "tmp"
    temporary.mkdir()
    command = [str(Path(args.java_home) / "bin/jshell"), "--feedback", "concise", "--class-path", classpath,
               "-J-Djava.io.tmpdir=" + str(temporary), "-R-Djava.io.tmpdir=" + str(temporary),
               "-J-Djava.util.prefs.userRoot=" + str(out / "preferences"),
               "-R-Djava.util.prefs.userRoot=" + str(out / "preferences"), str(script)]
    result = subprocess.run(command, cwd=root, env=environment, capture_output=True, text=True, timeout=240)
    output = result.stdout + result.stderr
    for key in ("FILES_MEMORY_LIVE_DB_URL", "FILES_MEMORY_LIVE_DB_USER", "FILES_MEMORY_LIVE_DB_PASSWORD"):
        if environment.get(key):
            output = output.replace(environment[key], "[REDACTED_SECRET]")
    (out / "execution.log").write_text(output)
    unchanged = all(hashlib.sha256((root / path).read_bytes()).hexdigest() == digest for path, digest in hashes.items())
    count = len(re.findall(r"^PASS FILES_MEMORY_LIVE_", output, re.M))
    marker = re.search(r"^FILES_MEMORY_LIVE_PASSED checks=(\d+)$", output, re.M)
    success_marker = bool(marker and int(marker[1]) == count == 27) if args.execute else "FILES_MEMORY_LIVE_PREPARED database=false" in output
    passed = bool(result.returncode == 0 and unchanged and success_marker
                  and not re.search(r"FILES_MEMORY_LIVE_FAILED|(?m:^(?:\|\s*)?(?:Error:|错误:)|^FAIL FILES_MEMORY_LIVE_)", output))
    record = dict(cwd=str(root), command=command, execute=args.execute, database=args.database, schema=args.schema,
                  processExitCode=result.returncode, wrapperExitCode=0 if passed else 1, passed=passed,
                  checks=count, sourceAndClassesUnchanged=unchanged, sha256=hashes,
                  dependenciesSha256=hashlib.sha256(dependencies_path.read_bytes()).hexdigest(),
                  coverage="real MyBatis/Data/Service and PG9.2.4 only with execute; S3/Qdrant are explicit external-boundary fixtures; no real embedding")
    (out / "result.json").write_text(json.dumps(record, ensure_ascii=False, indent=2) + "\n")
    for line in output.splitlines():
        if re.match(r"^(?:PASS FILES_MEMORY_LIVE_|FAIL FILES_MEMORY_LIVE_|FILES_MEMORY_LIVE_)", line):
            print(line)
    print("FILES_MEMORY_LIVE_EVIDENCE=" + str(out.relative_to(root)))
    print("FILES_MEMORY_LIVE_WRAPPER_EXIT=" + str(0 if passed else 1))
    return 0 if passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
