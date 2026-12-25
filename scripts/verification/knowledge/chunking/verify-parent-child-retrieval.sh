#!/usr/bin/env bash
# 定向编译与合成内存协作者；不访问业务库、真实模型或向量服务。
set -euo pipefail
retrieval_root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$retrieval_root"
retrieval_jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
retrieval_output="${KNOWLEDGE_PARENT_CHILD_RETRIEVAL_EVIDENCE_DIR:-$retrieval_root/evidence/knowledge-parent-child-20261105/retrieval}"
retrieval_mode="${1:-green}"
if [[ "$retrieval_mode" != "green" && "$retrieval_mode" != "legacy" ]]; then
  echo "用法: bash scripts/verification/knowledge/chunking/verify-parent-child-retrieval.sh [green|legacy]" >&2
  exit 2
fi
mkdir -p "$retrieval_output/$retrieval_mode/classes" "$retrieval_output/dependencies"
/usr/bin/python3 - "$retrieval_output" "$retrieval_mode" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target = output / 'dependencies' / pathlib.PurePosixPath(name).name
            if not target.exists():
                target.write_bytes(jar.read(name))
            paths.append(str(target))
(output / 'dependencies.classpath').write_text(':'.join(paths))
if sys.argv[2] == 'legacy':
    package = pathlib.Path('com/shenzhenenergy/newplatform/knowledge')
    baseline = output / 'legacy-baseline' / package
    if not baseline.exists():
        baseline.mkdir(parents=True)
        for source in (pathlib.Path('server/target/classes') / package).glob('KnowledgeService*.class'):
            (baseline / source.name).write_bytes(source.read_bytes())
PY
retrieval_classpath="server/target/classes:$(<"$retrieval_output/dependencies.classpath")"
retrieval_sources=(server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/{KnowledgeData,KnowledgeRows}.java)
retrieval_sourcepath=""
if [[ "$retrieval_mode" == "legacy" ]]; then
  retrieval_classpath="$retrieval_output/legacy-baseline:$retrieval_classpath"
fi
if [[ "$retrieval_mode" == "green" ]]; then
  retrieval_sourcepath="server/src/main/java"
  retrieval_sources+=(server/src/main/java/com/shenzhenenergy/newplatform/knowledge/{KnowledgeService,GraphService,DocumentChunker,KnowledgeTypes}.java)
fi
"$retrieval_jdk/bin/javac" --release 21 -encoding UTF-8 -sourcepath "$retrieval_sourcepath" \
  -cp "$retrieval_classpath" -d "$retrieval_output/$retrieval_mode/classes" \
  ${retrieval_sources[@]+"${retrieval_sources[@]}"} scripts/verification/knowledge/chunking/ParentChildRetrievalProbe.java \
  2>&1 | tee "$retrieval_output/$retrieval_mode/compile.log"
"$retrieval_jdk/bin/java" -cp "$retrieval_output/$retrieval_mode/classes:$retrieval_classpath" \
  com.shenzhenenergy.newplatform.knowledge.ParentChildRetrievalProbe "$retrieval_output" "$retrieval_mode" \
  2>&1 | tee "$retrieval_output/$retrieval_mode/probe.log"
