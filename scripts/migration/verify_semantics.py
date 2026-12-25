#!/usr/bin/env python3
"""启动只读JShell语义对账，核验明确标记；所有输出限定在semantics证据目录。"""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys


def main():
    """语法检查无需数据库；正式模式只允许正式库或明确的恢复库。"""
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--syntax-only", action="store_true")
    parser.add_argument("--source-schema")
    parser.add_argument("--target-schema")
    # 数据库选择必须进入连接身份核对；恢复库必须显式使用专用命名。
    parser.add_argument("--database", default="agent_platform",
                        help="agent_platform或newplatform_restore_YYYYMMDD_HHMMSS")
    parser.add_argument("--retained-fixtures", default=str(root / "scripts/migration/retained-fixtures.json"))
    parser.add_argument("--java-home", default="/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home")
    parser.add_argument("--classpath-file", default=str(root / "evidence/environment/dependencies.classpath"))
    parser.add_argument("--output-dir")
    args = parser.parse_args()
    if not re.fullmatch(r"agent_platform|newplatform_restore_[0-9]{8}_[0-9]{6}", args.database):
        parser.error("database必须为agent_platform或带时间戳的newplatform_restore恢复库")
    if not args.syntax_only:
        for schema in (args.source_schema, args.target_schema):
            if not schema or not re.fullmatch(r"[a-z][a-z0-9_]{0,62}", schema):
                parser.error("正式模式必须显式提供合法的source-schema和target-schema")
        endpoint = os.environ.get("NEWPLATFORM_DB_URL", "").split("?", 1)[0]
        if endpoint != "jdbc:postgresql://127.0.0.1:5432/" + args.database:
            parser.error("数据库地址必须为127.0.0.1:5432且数据库名必须匹配database参数")
        if not all(os.environ.get(k) for k in ("NEWPLATFORM_DB_USER", "NEWPLATFORM_DB_PASSWORD")):
            parser.error("数据库用户与密码必须通过环境变量提供")
    evidence = (root / "evidence/relational/semantics").resolve()
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S_%fZ")
    output = Path(args.output_dir).resolve() if args.output_dir else evidence / stamp
    if output == evidence or evidence not in output.parents:
        parser.error("output-dir必须位于evidence/relational/semantics下的独立目录")
    output.mkdir(parents=True, exist_ok=False)
    for directory in ("tmp", "prefs", "prefs-system"):
        (output / directory).mkdir()
    cp = Path(args.classpath_file).read_text().strip().split(os.pathsep)
    cache = (root / ".cache/m2").resolve()
    if not cp or any(not Path(p).is_file() or cache not in Path(p).resolve().parents for p in cp):
        parser.error("classpath必须全部为现有.cache/m2依赖")
    script = root / "scripts/migration/verify_semantics.jsh"
    env = os.environ.copy()
    env.update(SEMANTICS_OUTPUT=str(output), SEMANTICS_SYNTAX_ONLY="1" if args.syntax_only else "0",
               SEMANTICS_SOURCE_SCHEMA=args.source_schema or "", SEMANTICS_TARGET_SCHEMA=args.target_schema or "",
               SEMANTICS_DATABASE=args.database,
               SEMANTICS_FIXTURES=str(Path(args.retained_fixtures).resolve()))
    command = [str(Path(args.java_home) / "bin/jshell"), "--class-path",
               os.pathsep.join([str(root / "server/target/classes")] + cp),
               "-J-Djava.io.tmpdir=" + str(output / "tmp"), "-R-Djava.io.tmpdir=" + str(output / "tmp"),
               "-J-Djava.util.prefs.userRoot=" + str(output / "prefs"),
               "-R-Djava.util.prefs.userRoot=" + str(output / "prefs"),
               "-J-Djava.util.prefs.systemRoot=" + str(output / "prefs-system"),
               "-R-Djava.util.prefs.systemRoot=" + str(output / "prefs-system"), str(script)]
    # 原始stdout只留内存，防止依赖日志或异常消息将业务值写入证据文件。
    process = subprocess.run(command, cwd=root, env=env, stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, timeout=1800)
    markers = re.findall(r"SEMANTICS_(?:SYNTAX_OK routes=45 assertions=\d+|FINISHED compared=\d+ differences=\d+|FAILED)", process.stdout)
    metadata = {"jshellExitCode": process.returncode, "markers": markers,
                "capturedOutputSha256": hashlib.sha256(process.stdout.encode()).hexdigest(),
                "scriptSha256": hashlib.sha256(script.read_bytes()).hexdigest(),
                "classpathSha256": hashlib.sha256(os.pathsep.join(cp).encode()).hexdigest(),
                "mode": "syntax-only" if args.syntax_only else "database", "expectedDatabase": args.database}
    (output / "launcher.json").write_text(json.dumps(metadata, indent=2) + "\n")
    expected = "SEMANTICS_SYNTAX_OK routes=45 assertions=" if args.syntax_only else "SEMANTICS_FINISHED"
    valid = (process.returncode == 0 and len(markers) == 1 and markers[0].startswith(expected)
             and "SEMANTICS_FAILED" not in process.stdout and not re.search(r"(?m)^\|\s*(Error:|错误:)", process.stdout)
             and (output / "summary.json").is_file())
    if valid:
        summary = json.loads((output / "summary.json").read_text())
        # 成功证据必须来自实际文件读取，并同时通过批准版本与运行前后稳定性核对。
        policy_hashes = summary.get("normalizationPolicyHashes", {})
        policy_paths = summary.get("normalizationPolicyPaths", {})
        valid = (summary.get("routeCount") == 45 and len(policy_hashes) == 7
                 and policy_hashes.keys() == policy_paths.keys()
                 and policy_hashes == summary.get("approvedNormalizationPolicyHashes")
                 and summary.get("normalizationPoliciesApproved") is True
                 and summary.get("normalizationPoliciesStable") is True
                 and all(Path(policy_paths[key]).resolve(strict=True) ==
                         (root / "evidence/relational" / key).resolve(strict=True)
                         and hashlib.sha256(Path(policy_paths[key]).read_bytes()).hexdigest() == value
                         for key, value in policy_hashes.items()))
        if args.syntax_only:
            parsed = re.fullmatch(r"SEMANTICS_SYNTAX_OK routes=45 assertions=(\d+)", markers[0])
            valid = (valid and summary.get("status") == "SYNTAX_OK" and parsed is not None
                     and int(parsed[1]) == summary.get("comparatorAssertions")
                     and summary.get("normalizationAssertions", 0) > 0
                     and summary.get("policyAssertions") == 7
                     and summary.get("comparatorAssertions") == summary.get("normalizationAssertions") + summary.get("policyAssertions") + 3)
        else:
            differences = output / "differences.jsonl"
            count = sum(1 for _ in differences.open()) if differences.exists() else -1
            normalizations = output / "normalizations.jsonl"
            normalized_count = sum(1 for _ in normalizations.open()) if normalizations.exists() else -1
            parsed = re.fullmatch(r"SEMANTICS_FINISHED compared=(\d+) differences=(\d+)", markers[0])
            valid = (valid and parsed is not None and int(parsed[1]) == summary.get("comparedCount")
                     and int(parsed[2]) == summary.get("differenceCount") == count
                     and summary.get("normalizationCount") == normalized_count
                     and summary.get("transactionReadOnly") is True and summary.get("databaseVersionNum") in (90204, 90223)
                     and summary.get("databaseName") == args.database)
    if not valid:
        print("SEMANTICS_LAUNCH_FAILED output=" + str(output))
        return 2
    print(markers[0])
    print("SEMANTICS_OUTPUT=" + str(output))
    return 0 if args.syntax_only or summary["differenceCount"] == 0 else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.SubprocessError) as failure:
        # 不输出原异常文本，路径/命令异常也可能含凭证或业务值。
        print("SEMANTICS_LAUNCH_FAILED type=" + type(failure).__name__)
        sys.exit(2)
