#!/usr/bin/env bash
# 只编译当前组织目录源码并运行内存Controller/Data及MyBatis静态契约；不启动服务、不执行SQL。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
export JAVA_HOME="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
export PATH="$JAVA_HOME/bin:$PATH"
java_major="$("$JAVA_HOME/bin/java" -version 2>&1 | /usr/bin/sed -n '1s/.*version "\([0-9]*\).*/\1/p')"
if [[ "$java_major" != "21" ]]; then
  printf '%s\n' '组织目录隔离验证要求JDK 21，请设置NEWPLATFORM_JAVA_HOME。' >&2
  exit 2
fi
output="${NEWPLATFORM_ORGANIZATION_EVIDENCE_DIR:-$root/evidence/organization-picker-20261104/directory}"
mkdir -p "$output/classes"
# 依赖只取自已有JAR，不触发Maven、联网下载或业务进程。
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
jar_path = pathlib.Path('server/target/newplatform-server-1.0.0.jar')
if not jar_path.is_file():
    raise SystemExit('缺少已构建后端JAR，请按项目说明准备产物。')
paths = []
with zipfile.ZipFile(jar_path) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
            paths.append(str(path))
if not paths:
    raise SystemExit('已有JAR不含BOOT-INF/lib依赖。')
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 21 -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/core/ApiException.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/PageRequest.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/PageResult.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/RecordDocument.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/Values.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/DomainRow.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/PersistenceSupport.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/identity/*.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/UserHubService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityController.java \
  scripts/verification/identity/OrganizationDirectoryProbe.java \
  scripts/verification/identity/IdentitySyncProbe.java \
  2>&1 | tee "$output/compile.log"
"$JAVA_HOME/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.OrganizationDirectoryProbe \
  2>&1 | tee "$output/probe.log"
"$JAVA_HOME/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.IdentitySyncProbe \
  2>&1 | tee "$output/sync-regression.log"
