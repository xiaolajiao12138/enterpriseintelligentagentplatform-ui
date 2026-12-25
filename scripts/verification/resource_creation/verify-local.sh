#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
source "$root/scripts/java21-env.sh"
evidence="evidence/resource-creation/dev-handoff-01"
mkdir -p "$evidence/probe-classes" "$evidence/default-chat-runtime"
probe_libs="$(mktemp -d)"
trap 'rm -rf -- "$probe_libs"' EXIT
unzip -q server/target/newplatform-server-1.0.0.jar 'BOOT-INF/lib/*' -d "$probe_libs"
classpath="server/target/classes:$probe_libs/BOOT-INF/lib/*"
javac -encoding UTF-8 --release 21 --add-modules jdk.httpserver -cp "$classpath" -d "$evidence/probe-classes" \
  scripts/verification/resource_creation/CreationProbe.java scripts/verification/resource_creation/DefaultChatResourceProbe.java
java --add-modules jdk.httpserver -cp "$evidence/probe-classes:$classpath" com.shenzhenenergy.newplatform.runtime.CreationProbe
java --add-modules jdk.httpserver -cp "$evidence/probe-classes:$classpath" \
  com.shenzhenenergy.newplatform.runtime.DefaultChatResourceProbe "$root/$evidence/default-chat-runtime"
