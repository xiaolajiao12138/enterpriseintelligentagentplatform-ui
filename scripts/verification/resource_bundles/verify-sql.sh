#!/usr/bin/env bash
# 仅使用本机已缓存镜像、任务自有无网络容器和合成最小关系表，不连接业务库。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
bundle_jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
output="${BUNDLE_SQL_EVIDENCE_DIR:-$root/evidence/resource-bundles-20261105/sql}"
mkdir -p "$output/classes"
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1])
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target = output / 'dependencies' / pathlib.PurePosixPath(name).name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(jar.read(name))
            paths.append(str(target))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(<"$output/dependencies.classpath")"
"$bundle_jdk/bin/javac" --release 21 -encoding UTF-8 -cp "$classpath" -d "$output/classes" scripts/verification/resource_bundles/BundleSqlProbe.java
"$bundle_jdk/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.assets.BundleSqlProbe "$output"
bundle_endpoint="unix://$HOME/.docker/run/docker.sock"
if [[ ! -S "$HOME/.docker/run/docker.sock" ]]; then bundle_endpoint='unix:///var/run/docker.sock'; fi
image="$(docker --host "$bundle_endpoint" image inspect newplatform-pg924:9.2.4 --format '{{.Id}}')"
container_id=''
cleanup() {
  if [[ -n "$container_id" ]]; then docker --host "$bundle_endpoint" rm --force --volumes "$container_id" > "$output/container-cleanup.log" 2>&1; fi
}
trap cleanup EXIT
bundle_password="$(/usr/bin/uuidgen)"
container_id="$(docker --host "$bundle_endpoint" run --detach --network none --name "bundle-members-$(/usr/bin/uuidgen | tr '[:upper:]' '[:lower:]')" --label codex.task=bundle-members-20261105 --env POSTGRES_PASSWORD="$bundle_password" "$image")"
docker --host "$bundle_endpoint" inspect "$container_id" --format '{{json .HostConfig.NetworkMode}} {{json .HostConfig.PortBindings}} {{json .Mounts}}' > "$output/container-isolation.log"
ready=false
for attempt in $(seq 1 30); do
  if docker --host "$bundle_endpoint" exec --env PGPASSWORD="$bundle_password" "$container_id" psql -X -U postgres -d postgres -Atqc 'SELECT 1' > "$output/container-ready.log" 2>&1; then ready=true; break; fi
  sleep 1
done
if [[ "$ready" != true ]]; then docker --host "$bundle_endpoint" logs "$container_id" > "$output/container.log" 2>&1; exit 1; fi
docker --host "$bundle_endpoint" exec -i --env PGPASSWORD="$bundle_password" "$container_id" psql -X -q -A -t -v ON_ERROR_STOP=1 -U postgres -d postgres < "$output/bundle.sql" > "$output/sql-results.log" 2>&1
rg '^RESOURCE_BUNDLE_SQL_PASSED ' "$output/sql-results.log"
