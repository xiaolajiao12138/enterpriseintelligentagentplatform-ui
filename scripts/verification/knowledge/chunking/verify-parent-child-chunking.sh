#!/usr/bin/env bash
# 仅编译当前分块算法；不调用业务服务、模型、向量库或数据库。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
output="${KNOWLEDGE_PARENT_CHILD_EVIDENCE_DIR:-$root/evidence/knowledge-parent-child-20261105/algorithm/green}"
mkdir -p "$output/classes"
sources=(server/src/main/java/com/shenzhenenergy/newplatform/core/ApiException.java
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeTypes.java
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DocumentChunker.java
  scripts/verification/knowledge/chunking/ParentChildChunkingProbe.java)
shasum -a 256 "${sources[@]}" > "$output/source-state.sha256"
"$jdk/bin/javac" -encoding UTF-8 --release 21 -cp server/target/classes -d "$output/classes" "${sources[@]}" \
  2>&1 | tee "$output/compile.log"
set +e
"$jdk/bin/java" -cp "$output/classes:server/target/classes" \
  com.shenzhenenergy.newplatform.knowledge.ParentChildChunkingProbe 2>&1 | tee "$output/probe.log"
status=${PIPESTATUS[0]}
set -e
printf 'probe_exit=%s\n' "$status" | tee "$output/result.log"
exit "$status"
