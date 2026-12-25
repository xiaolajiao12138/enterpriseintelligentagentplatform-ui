#!/usr/bin/env bash
# offline仅自有协议/内存夹具；live仅创建、删点和清理本任务随机命名的合成Qdrant集合。
set -euo pipefail
audit_root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$audit_root"
source scripts/java21-env.sh
audit_mode="${1:-offline}"
if [[ "$audit_mode" != offline && "$audit_mode" != live ]]; then exit 2; fi
audit_output="${ATTACHMENT_INDEX_AUDIT_EVIDENCE_DIR:-$audit_root/evidence/attachment-index-audit-20261122/$audit_mode}"
mkdir -p "$audit_output/classes" "$audit_output/dependencies"
/usr/bin/python3 - "$audit_output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
dependencies=[]
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target=output/'dependencies'/pathlib.PurePosixPath(name).name
            if not target.exists(): target.write_bytes(jar.read(name))
            dependencies.append(str(target))
        elif name.startswith('BOOT-INF/classes/') and not name.endswith('/'):
            target=output/'baseline-classes'/name.removeprefix('BOOT-INF/classes/')
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(jar.read(name))
(output/'dependencies.classpath').write_text(':'.join(dependencies))
PY
audit_classpath="$audit_output/baseline-classes:$(<"$audit_output/dependencies.classpath")"
"$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 -sourcepath '' -cp "$audit_classpath" -d "$audit_output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/VectorStoreGateway.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/PostgresVectorStore.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/migration/AttachmentIndexAudit.java \
  scripts/verification/attachment_migration/AttachmentIndexAuditProbe.java \
  2>&1 | tee "$audit_output/compile.log"
"$JAVA_HOME/bin/java" -cp "$audit_output/classes:$audit_classpath" \
  com.shenzhenenergy.newplatform.knowledge.migration.AttachmentIndexAuditProbe "$audit_mode" \
  2>&1 | tee "$audit_output/probe.log"
