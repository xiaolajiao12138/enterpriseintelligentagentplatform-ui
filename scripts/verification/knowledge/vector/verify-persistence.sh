#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-/Users/star/Library/Java/JavaVirtualMachines/graalvm-jdk-21.0.7/Contents/Home}"
output="${KNOWLEDGE_VECTOR_PERSISTENCE_EVIDENCE_DIR:-$root/evidence/knowledge-vector-20261105/persistence/security-green}"
mkdir -p "$output/classes" "$output/dependencies"
shasum -a 256 \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/AccessService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/Actor.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/access/AccessData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/storage/ContentData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/CredentialCipher.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeVectorCredentials.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeVectorSettings.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeStatistics.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetDefinitionCodec.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetFieldCoverage.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/KnowledgeData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/KnowledgeRows.java \
  server/src/main/resources/mapper/assets/KnowledgeBaseDefinitionMapper.xml \
  server/src/main/resources/mapper/knowledge/KnowledgeMapper.xml \
  > "$output/source-state.sha256"
/usr/bin/python3 - "$output" <<'PY'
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
classpath="server/target/classes:$(<"$output/dependencies.classpath")"
"$jdk/bin/javac" --release 21 -encoding UTF-8 -sourcepath server/src/main/java -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetDefinitionCodec.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/assets/AssetFieldCoverage.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/KnowledgeData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeStatistics.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeVectorSettings.java \
  server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeVectorCredentials.java \
  scripts/verification/knowledge/vector/VectorPersistenceProbe.java \
  2>&1 | tee "$output/compile.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.persistence.assets.VectorPersistenceProbe \
  2>&1 | tee "$output/probe.log"
