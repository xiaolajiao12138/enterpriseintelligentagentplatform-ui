#!/usr/bin/env bash
# 无数据库、无HTTP、无业务服务；仅编译当前源码并运行可回滚内存Mapper探针。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
batch_jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
if [[ "$("$batch_jdk/bin/java" -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')" != "21" ]]; then
  printf '%s\n' '组织批量验证要求 JDK 21，请设置 NEWPLATFORM_JAVA_HOME。' >&2
  exit 2
fi
output="${ORGANIZATION_BATCH_EVIDENCE_DIR:-$root/evidence/organization-picker-20261104/batch}"
mkdir -p "$output/classes"
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
jar_path = pathlib.Path('server/target/newplatform-server-1.0.0.jar')
if not jar_path.is_file():
    raise SystemExit('缺少已构建后端JAR；本脚本不下载依赖或构建业务服务。')
paths = []
with zipfile.ZipFile(jar_path) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
            paths.append(str(path))
if not paths:
    raise SystemExit('已有JAR缺少依赖。')
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
"$batch_jdk/bin/javac" -encoding UTF-8 --release 21 -sourcepath server/src/main/java -Xprefer:source \
  -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/RoleService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/RoleController.java \
  server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceBundleService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceBundleController.java \
  scripts/verification/identity/OrganizationBatchProbe.java \
  2>&1 | tee "$output/compile.log"
"$batch_jdk/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.OrganizationBatchProbe \
  2>&1 | tee "$output/probe.log"
