#!/usr/bin/env bash
# 当前源码的组织选择边界回归；不联网、不启动服务、不执行SQL。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
if [[ "$("$jdk/bin/java" -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')" != "21" ]]; then
  printf '%s\n' '组织范围验证要求 JDK 21。' >&2
  exit 2
fi
output="${ORGANIZATION_SCOPE_EVIDENCE_DIR:-$root/evidence/platform-admin-20261104/organization-scope/green}"
mkdir -p "$output/classes" "$output/dependencies"
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.write_bytes(jar.read(name))
            paths.append(str(path))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
source_root="${ORGANIZATION_SCOPE_SOURCE_ROOT:-server/src/main/java}"
"$jdk/bin/javac" -encoding UTF-8 --release 21 -sourcepath server/src/main/java -cp "$classpath" -d "$output/classes" \
  "$source_root/com/shenzhenenergy/newplatform/identity/IdentityController.java" \
  "$source_root/com/shenzhenenergy/newplatform/identity/UserHubService.java" \
  "$source_root/com/shenzhenenergy/newplatform/identity/AccessService.java" \
  "$source_root/com/shenzhenenergy/newplatform/operations/OperationsQueryService.java" \
  "$source_root/com/shenzhenenergy/newplatform/assets/ResourceService.java" \
  "$source_root/com/shenzhenenergy/newplatform/persistence/identity/OrganizationListFilter.java" \
  "$source_root/com/shenzhenenergy/newplatform/persistence/identity/IdentityListFilter.java" \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/Actor.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/IdentityService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/identity/IdentityData.java \
  scripts/verification/identity/OrganizationScopeProbe.java \
  scripts/verification/identity/OrganizationDirectoryProbe.java \
  scripts/verification/identity/IdentitySyncProbe.java \
  2>&1 | tee "$output/compile.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.identity.OrganizationScopeProbe \
  2>&1 | tee "$output/probe.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.identity.OrganizationDirectoryProbe \
  2>&1 | tee "$output/directory-regression.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.identity.IdentitySyncProbe \
  2>&1 | tee "$output/sync-regression.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.identity.OrganizationScopeProbe --emit-sql "$output/scope.sql" \
  2>&1 | tee "$output/emit-sql.log"
