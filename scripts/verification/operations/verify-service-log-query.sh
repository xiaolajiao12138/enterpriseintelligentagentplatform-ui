#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/../../.." && pwd)"
source "$root/scripts/java21-env.sh"
jar="${SERVICE_LOG_QUERY_JAR:-$root/server/target/newplatform-server-1.0.0.jar}"
test -f "$jar"
probe_dir="$(mktemp -d)"
trap 'rm -rf -- "$probe_dir"' EXIT
unzip -oq "$jar" 'BOOT-INF/classes/*' 'BOOT-INF/lib/*.jar' -d "$probe_dir"
cd "$probe_dir"
java -cp 'BOOT-INF/classes:BOOT-INF/lib/*' \
  "$root/server/src/test/java/com/shenzhenenergy/newplatform/operations/ServiceLogQueryProbe.java"
