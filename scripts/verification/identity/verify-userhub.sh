#!/usr/bin/env bash
# 仅运行合成人员/部门、内存 HTTP 与可回滚持久化替身；不连接数据库或真实用户中心。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
export JAVA_HOME="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
export PATH="$JAVA_HOME/bin:$PATH"
java_major="$("$JAVA_HOME/bin/java" -version 2>&1 | /usr/bin/sed -n '1s/.*version "\([0-9]*\).*/\1/p')"
if [[ "$java_major" != "21" ]]; then
  printf '%s\n' '用户中心隔离验证要求 JDK 21，请设置 NEWPLATFORM_JAVA_HOME。' >&2
  exit 2
fi
output="${IDENTITY_VERIFY_EVIDENCE_DIR:-$root/evidence/userhub-20261104}"
mkdir -p "$output/classes" "$output/sync"
# 依赖只从已有构建包中解压，不触发 Maven、依赖下载或业务服务启动。
/usr/bin/python3 - "$output/sync" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
jar_path = pathlib.Path('server/target/newplatform-server-1.0.0.jar')
if not jar_path.is_file():
    raise SystemExit('缺少已构建后端 JAR，请先按项目构建说明准备产物。')
paths = []
with zipfile.ZipFile(jar_path) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
            paths.append(str(path))
if not paths:
    raise SystemExit('已有 JAR 不含 BOOT-INF/lib 依赖。')
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/sync/dependencies.classpath")"
"$JAVA_HOME/bin/javac" -encoding UTF-8 --release 21 -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/core/ApiException.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/PageRequest.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/PageResult.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/RecordDocument.java \
  server/src/main/java/com/shenzhenenergy/newplatform/core/Values.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/DomainRow.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/PersistenceSupport.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/TransactionMapper.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/LegacyRecord.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/shared/LegacyImportHandler.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/identity/*.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/role/*.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/UserHubClient.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/UserHubService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/Actor.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityService.java \
  scripts/verification/identity/UserHubClientProbe.java \
  scripts/verification/identity/IdentitySyncProbe.java \
  2>&1 | tee "$output/sync/compile.log"
"$JAVA_HOME/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.UserHubClientProbe \
  2>&1 | tee "$output/sync/client.log"
"$JAVA_HOME/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.identity.IdentitySyncProbe \
  2>&1 | tee "$output/sync/sync.log"
