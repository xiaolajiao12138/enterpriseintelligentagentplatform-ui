#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
source "$root/scripts/java21-env.sh"
evidence="evidence/resource-creation/dev-handoff-01/final"
mkdir -p "$evidence"
printf 'label\tstarted_at\tfinished_at\texit_code\tcommand\n' > "$evidence/commands.tsv"
record() {
  local label="$1"
  shift
  local started_at command_exit quoted_command
  started_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  LC_ALL=C printf -v quoted_command '%q ' "$@"
  printf 'RUN %s\n' "$label"
  if "$@" > "$evidence/$label.log" 2>&1; then command_exit=0; else command_exit=$?; fi
  printf '%s\t%s\t%s\t%s\t%s\n' "$label" "$started_at" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$command_exit" "$quoted_command" >> "$evidence/commands.tsv"
  tail -n 5 "$evidence/$label.log"
  printf 'EXIT_CODE=%s\n' "$command_exit"
  return "$command_exit"
}
record npm-ci npm --prefix web ci --cache "$root/.cache/npm" --no-audit --no-fund
record server-package mvn --batch-mode --no-transfer-progress -f server/pom.xml -Dmaven.repo.local="$root/.cache/m2" -Dmaven.test.skip=true package
record sdk-protocol node web/scripts/verify-resource-creation.mjs --suite protocol
record java-lifecycle bash scripts/verification/resource_creation/verify-local.sh
record schema bash scripts/verification/resource_creation/verify-schema.sh
record vue-renderer node web/scripts/verify-resource-creation.mjs --suite renderer
record web-build npm --prefix web run build
record sse-regression npm --prefix web run verify:sse
record whitespace git diff --check
printf 'RESOURCE_CREATION_NO_SERVICES_PASSED database=NOT_EXECUTED business_server=NOT_STARTED browser=NOT_EXECUTED\n'
