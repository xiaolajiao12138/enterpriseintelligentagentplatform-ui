#!/usr/bin/env bash
# 仅定向编译本任务源码和合成探针，产物隔离到证据目录，不启动服务或访问业务库。
set -euo pipefail
project_root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$project_root"
source scripts/java21-env.sh
project_output="${PROJECT_KNOWLEDGE_EVIDENCE_DIR:-$project_root/evidence/project-knowledge-20261122/backend}"
mkdir -p "$project_output/classes" "$project_output/dependencies"
/usr/bin/python3 - "$project_output" <<'PY'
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
        elif name.startswith('BOOT-INF/classes/') and not name.endswith('/'):
            target = output / 'baseline-classes' / name.removeprefix('BOOT-INF/classes/')
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(jar.read(name))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
project_classpath="$project_output/baseline-classes:$(<"$project_output/dependencies.classpath")"
project_agent_source="${PROJECT_KNOWLEDGE_AGENT_SOURCE:-server/src/main/java/com/shenzhenenergy/newplatform/runtime/AgentExecution.java}"
"$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 -sourcepath '' -cp "$project_classpath" -d "$project_output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/ExecutionScope.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/AccessService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunKnowledgeContext.java \
  server/src/main/java/com/shenzhenenergy/newplatform/runtime/RunService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/runtime/RuntimeController.java \
  "$project_agent_source" scripts/verification/runtime/ProjectKnowledgeScopeProbe.java \
  2>&1 | tee "$project_output/compile.log"
"$JAVA_HOME/bin/java" -cp "$project_output/classes:$project_classpath" \
  com.shenzhenenergy.newplatform.runtime.ProjectKnowledgeScopeProbe \
  2>&1 | tee "$project_output/probe.log"
