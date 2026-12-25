#!/usr/bin/env bash
# 只使用内存替身，无数据库、业务服务或外部模型调用。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
export JAVA_HOME="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
export PATH="$JAVA_HOME/bin:$PATH"
output="$root/evidence/skill-preview-20261104"
mkdir -p "$output/classes"
# 复用已构建JAR的准确依赖集合，离线运行且不触发Maven远程缓存重验。
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
            paths.append(str(path))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
javac -encoding UTF-8 --release 21 -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/SkillService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/capabilities/CapabilityController.java \
  scripts/verification/skills/SkillPreviewProbe.java
java -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.capabilities.SkillPreviewProbe
