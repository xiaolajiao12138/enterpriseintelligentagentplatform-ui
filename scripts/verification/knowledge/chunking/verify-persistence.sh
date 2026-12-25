#!/usr/bin/env bash
# 只使用当前源码和已有后端依赖，不连接数据库、模型或业务服务。
set -euo pipefail
chunking_root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$chunking_root"
chunking_jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
chunking_output="${CHUNKING_PERSISTENCE_EVIDENCE_DIR:-$chunking_root/evidence/knowledge-chunking-20261105/persistence}"
mkdir -p "$chunking_output/classes" "$chunking_output/dependencies"
/usr/bin/python3 - "$chunking_output" <<'PY'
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
PY
chunking_classpath="server/target/classes:$(<"$chunking_output/dependencies.classpath")"
"$chunking_jdk/bin/javac" --release 21 -encoding UTF-8 -sourcepath server/src/main/java \
  -cp "$chunking_classpath" -d "$chunking_output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetDefinitionCodec.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetFieldCoverage.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/KnowledgeData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeStatistics.java \
  scripts/verification/knowledge/chunking/ChunkingPersistenceProbe.java \
  2>&1 | tee "$chunking_output/compile.log"
"$chunking_jdk/bin/java" -cp "$chunking_output/classes:$chunking_classpath" \
  com.shenzhenenergy.newplatform.persistence.assets.ChunkingPersistenceProbe \
  2>&1 | tee "$chunking_output/probe.log"
