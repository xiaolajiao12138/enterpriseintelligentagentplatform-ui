#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
cd "$root"
source "$root/scripts/java21-env.sh"
evidence="${CREATION_RETURN_EVIDENCE:-evidence/resource-creation/dev-return-01}"
mkdir -p "$evidence/probe-classes"
mvn --offline --batch-mode --no-transfer-progress -f server/pom.xml -Dmaven.repo.local="$root/.cache/m2" \
  org.apache.maven.plugins:maven-dependency-plugin:3.9.0:build-classpath \
  -Dmdep.outputFile="$root/$evidence/dependencies.classpath" > "$evidence/dependency-classpath.log" 2>&1
classpath="server/target/classes:$(cat "$evidence/dependencies.classpath")"
javac -encoding UTF-8 --release 21 --add-modules jdk.httpserver -cp "$classpath" -d "$evidence/probe-classes" \
  scripts/verification/resource_creation/CreationProbe.java scripts/verification/resource_creation/DevReturnProbe.java
java --add-modules jdk.httpserver -Dcreation.return.evidence="$evidence" -cp "$evidence/probe-classes:$classpath" com.shenzhenenergy.newplatform.runtime.DevReturnProbe "${1:-all}"
