#!/usr/bin/env bash
# 仅在本机任务自有、无网络的PG9.2.4临时容器执行真实Mapper生成SQL。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
output="${ORGANIZATION_SCOPE_EVIDENCE_DIR:-$root/evidence/platform-admin-20261104/organization-scope/sql}"
mkdir -p "$output"
# 固定已确认的本机endpoint，DOCKER_CONTEXT不得覆盖它；不读取或使用远端context。
unset DOCKER_CONTEXT
export DOCKER_HOST='unix:///Users/star/.docker/run/docker.sock'
docker_endpoint="$DOCKER_HOST"
expected_image='sha256:0454315b8c54c3bc11e76724cfe2a8235516fc5bb0608408af2f780819b52386'
actual_image="$(docker --host "$docker_endpoint" image inspect newplatform-pg924:9.2.4 --format '{{.Id}}')"
if [[ "$actual_image" != "$expected_image" ]]; then
  printf '%s\n' '本机已缓存镜像与授权PG9.2.4摘要不符。' >&2
  exit 2
fi
ORGANIZATION_SCOPE_EVIDENCE_DIR="$output" bash scripts/verification/identity/verify-organization-scope.sh > "$output/preflight.log" 2>&1
container_id=''
container_name="organization-selection-scope-$(/usr/bin/uuidgen | tr '[:upper:]' '[:lower:]')"
cleanup() {
  if [[ -n "$container_id" ]]; then
    docker --host "$docker_endpoint" rm --force --volumes "$container_id" > "$output/container-cleanup.log" 2>&1
    container_id=''
  fi
}
trap cleanup EXIT
probe_password="$(/usr/bin/uuidgen)"
container_id="$(docker --host "$docker_endpoint" run --detach --network none --name "$container_name" \
  --label codex.task=organization-selection-scope-20261104 --env POSTGRES_PASSWORD="$probe_password" "$expected_image")"
printf '%s\n' "$container_id" > "$output/container-id.txt"
ready=false
for attempt in $(seq 1 30); do
  if docker --host "$docker_endpoint" exec --env PGPASSWORD="$probe_password" "$container_id" psql -X -U postgres -d postgres -Atqc 'SELECT 1' > "$output/container-ready.log" 2>&1; then
    ready=true
    break
  fi
  sleep 1
done
if [[ "$ready" != true ]]; then
  docker --host "$docker_endpoint" logs "$container_id" > "$output/container.log" 2>&1
  printf '%s\n' '任务自身临时PG9.2.4容器未就绪。' >&2
  exit 1
fi
docker --host "$docker_endpoint" inspect "$container_id" --format '{{json .HostConfig.NetworkMode}} {{json .HostConfig.PortBindings}} {{json .Mounts}}' > "$output/container-isolation.log"
docker --host "$docker_endpoint" exec -i --env PGPASSWORD="$probe_password" "$container_id" psql -X -q -A -t -v ON_ERROR_STOP=1 -U postgres -d postgres \
  < "$output/scope.sql" > "$output/sql-results.log" 2>&1
if ! rg -q '^ORGANIZATION_SCOPE_SQL_PASSED scenarios=38 version=9\.2\.4$' "$output/sql-results.log"; then
  printf '%s\n' '缺少PG9.2.4完整SQL断言成功标记。' >&2
  exit 1
fi
rg '^ORGANIZATION_SCOPE_SQL_PASSED ' "$output/sql-results.log"
