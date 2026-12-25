#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
evidence="evidence/resource-creation/dev-handoff-01"
jshell --class-path "server/target/classes:$(cat "$evidence/dependencies.classpath")" \
  scripts/verification/resource_creation/verify_contracts.jsh | tee "$evidence/schema-jshell.log"
rg --quiet --fixed-strings 'RESOURCE_CREATION_SCHEMA_PASSED checks=76 fixtures=66' "$evidence/schema-jshell.log"
