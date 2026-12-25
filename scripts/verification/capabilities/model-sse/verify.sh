#!/usr/bin/env bash
# 合成回环 HTTP；仅写独立临时输出，不连接业务库或外部模型。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
model_sse_java_home="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
model_sse_output="${MODEL_SSE_PROBE_DIR:-$(mktemp -d /private/tmp/newplatform-model-sse.XXXXXX)}"
model_sse_jar="${MODEL_SSE_BASE_JAR:-$root/server/target/newplatform-server-1.0.0.jar}"
mkdir -p "$model_sse_output/classes"
/usr/bin/python3 - "$model_sse_output" "$model_sse_jar" <<'PY'
from pathlib import Path
import sys,zipfile
output=Path(sys.argv[1])
with zipfile.ZipFile(sys.argv[2]) as jar:
 for name in jar.namelist():
  if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
   target=output/'lib'/Path(name).name
  elif name.startswith('BOOT-INF/classes/') and not name.endswith('/'):
   target=output/'baseline'/name.removeprefix('BOOT-INF/classes/')
  else:continue
  target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(jar.read(name))
PY
model_sse_classpath="$model_sse_output/baseline:$model_sse_output/lib/*"
"$model_sse_java_home/bin/javac" --release 21 -encoding UTF-8 -cp "$model_sse_classpath" -d "$model_sse_output/classes" \
  scripts/verification/capabilities/model-sse/stubs/AccessService.java \
  scripts/verification/capabilities/model-sse/stubs/SecretService.java \
  scripts/verification/capabilities/model-sse/stubs/UsageService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilitySupport.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityHttpClient.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/ModelService.java \
  scripts/verification/capabilities/model-sse/ModelServiceSseProbe.java
"$model_sse_java_home/bin/java" -cp "$model_sse_output/classes:$model_sse_classpath" com.shenzhenenergy.newplatform.capabilities.ModelServiceSseProbe
