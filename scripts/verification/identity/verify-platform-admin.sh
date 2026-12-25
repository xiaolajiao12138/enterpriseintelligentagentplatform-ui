#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
if [[ "$("$jdk/bin/java" -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')" != "21" ]]; then
  printf '%s\n' '平台管理员验证要求 JDK 21，请设置 NEWPLATFORM_JAVA_HOME。' >&2
  exit 2
fi
jar_path="$root/server/target/newplatform-server-1.0.0.jar"
if [[ ! -f "$jar_path" ]]; then
  printf '%s\n' '缺少已构建后端 JAR；本脚本不构建服务。' >&2
  exit 2
fi
output_root="$root/evidence/platform-admin-20261104/backend"
mkdir -p "$output_root"
candidate="${PLATFORM_ADMIN_EVIDENCE_DIR:?请设置 PLATFORM_ADMIN_EVIDENCE_DIR 为 evidence/platform-admin-20261104/backend/ 下的独立目录}"
run="$(/usr/bin/python3 - "$candidate" "$output_root" <<'PY'
import pathlib, sys
candidate, root = pathlib.Path(sys.argv[1]).resolve(), pathlib.Path(sys.argv[2]).resolve()
try:
    candidate.relative_to(root)
except ValueError:
    raise SystemExit('证据目录必须位于授权的 evidence/platform-admin-20261104/backend/ 下。')
print(candidate)
PY
)"
mkdir -p "$run/classes" "$run/dependencies"
/usr/bin/python3 - "$jar_path" "$run" <<'PY'
import pathlib, sys, zipfile
jar_path, output = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
paths = []
with zipfile.ZipFile(jar_path) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.write_bytes(jar.read(name))
            paths.append(str(path))
if not paths:
    raise SystemExit('已有JAR缺少依赖。')
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(<"$run/dependencies.classpath")"
role_service_source="${PLATFORM_ADMIN_ROLE_SERVICE_SOURCE:-server/src/main/java/com/shenzhenenergy/newplatform/identity/RoleService.java}"
"$jdk/bin/javac" -encoding UTF-8 --release 21 -sourcepath server/src/main/java -Xprefer:source \
  -cp "$classpath" -d "$run/classes" \
  "$role_service_source" \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/role/RoleData.java \
  scripts/verification/identity/PlatformAdminProbe.java 2>&1 | tee "$run/compile.log"
"$jdk/bin/java" -cp "$run/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.PlatformAdminProbe 2>&1 | tee "$run/probe.log"
