#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
jdk="$(/usr/libexec/java_home -v 21)"
if [[ "$("$jdk/bin/java" -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')" != "21" ]]; then
  printf '%s\n' 'Deleted bundle transfer probe requires JDK 21.' >&2
  exit 2
fi
output="${BUNDLE_VERIFY_EVIDENCE_DIR:-$root/evidence/resource-bundles-20261105/backend}"
mkdir -p "$output/classes" "$output/dependencies"
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
jar_path = pathlib.Path('server/target/newplatform-server-1.0.0.jar')
if not jar_path.is_file():
    raise SystemExit('Missing prebuilt server JAR; this runner does not build the server.')
paths = []
with zipfile.ZipFile(jar_path) as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
            paths.append(str(path))
if not paths:
    raise SystemExit('Prebuilt server JAR contains no BOOT-INF/lib dependencies.')
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(<"$output/dependencies.classpath")"
"$jdk/bin/javac" -encoding UTF-8 --release 21 -sourcepath server/src/main/java -Xprefer:source \
  -cp "$classpath" -d "$output/classes" \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/access/AccessMapper.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/access/AccessData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/AccessService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/identity/RoleService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/openapi/ApiKeyService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/openapi/OpenApiData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/openapi/OpenApiMapper.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/operations/OperationsData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/operations/OperationsMapper.java \
  server/src/main/java/com/shenzhenenergy/newplatform/operations/AuditChainService.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/role/RoleData.java \
  server/src/main/java/com/shenzhenenergy/newplatform/persistence/role/RoleMapper.java \
  server/src/main/java/com/shenzhenenergy/newplatform/assets/ResourceBundleService.java \
  scripts/verification/resource_bundles/DeletedBundleTransferProbe.java \
  2>&1 | tee "$output/compile.log"
"$jdk/bin/java" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.assets.DeletedBundleTransferProbe \
  2>&1 | tee "$output/probe.log"
