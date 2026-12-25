#!/usr/bin/env bash
# 仅合成回环 HTTP，隔离编译到 /tmp，不连接业务库、私有配置或真实模型。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
attachment_model_java="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
attachment_model_output="${ATTACHMENT_MODEL_PROBE_DIR:-$(mktemp -d /private/tmp/newplatform-attachment-models.XXXXXX)}"
attachment_model_jar="${ATTACHMENT_MODEL_BASE_JAR:-$root/server/target/newplatform-server-1.0.0.jar}"
mkdir -p "$attachment_model_output/classes"
/usr/bin/python3 - "$attachment_model_output" "$attachment_model_jar" <<'PY'
from pathlib import Path
import sys, zipfile
output = Path(sys.argv[1])
with zipfile.ZipFile(sys.argv[2]) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target = output / 'lib' / Path(name).name
        elif name.startswith('BOOT-INF/classes/') and not name.endswith('/'):
            target = output / 'baseline' / name.removeprefix('BOOT-INF/classes/')
        else:
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(jar.read(name))
PY
attachment_model_cp="$attachment_model_output/baseline:$attachment_model_output/lib/*"
"$attachment_model_java/bin/javac" --release 21 -encoding UTF-8 -cp "$attachment_model_cp" -d "$attachment_model_output/classes" \
  scripts/verification/capabilities/model-sse/stubs/AccessService.java \
  scripts/verification/capabilities/model-sse/stubs/UsageService.java \
  scripts/verification/capabilities/attachment-models/stubs/SecretService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilitySupport.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityHttpClient.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/AttachmentModelConnections.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/ModelService.java \
  scripts/verification/capabilities/attachment-models/AttachmentModelConnectionsProbe.java \
  scripts/verification/capabilities/model-sse/ModelServiceSseProbe.java
"$attachment_model_java/bin/java" -cp "$attachment_model_output/classes:$attachment_model_cp" com.shenzhenenergy.newplatform.capabilities.AttachmentModelConnectionsProbe
"$attachment_model_java/bin/java" -cp "$attachment_model_output/classes:$attachment_model_cp" com.shenzhenenergy.newplatform.capabilities.ModelServiceSseProbe
