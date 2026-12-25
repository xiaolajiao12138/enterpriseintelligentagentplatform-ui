#!/usr/bin/env bash
# 仅隔离编译与任务自有127.0.0.1协议替身，不修改主target、访问真实S3或启动平台服务。
set -euo pipefail
repo=$(cd "$(dirname "$0")/../../.." && pwd)
source "$repo/scripts/java21-env.sh"
output=${1:-"$repo/evidence/attachment-s3-conditional-$(date +%Y%m%d-%H%M%S)"}
mkdir -p "$output/dependencies" "$output/classes" "$output/tmp"
unzip -oq "$repo/server/target/newplatform-server-1.0.0.jar" 'BOOT-INF/lib/*' 'BOOT-INF/classes/*' -d "$output/dependencies"
classpath="$output/dependencies/BOOT-INF/classes:$output/dependencies/BOOT-INF/lib/*"
"$JAVA_HOME/bin/javac" --release 21 --add-modules jdk.httpserver -encoding UTF-8 -cp "$classpath" -d "$output/classes" \
  "$repo/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/FileService.java" \
  "$repo/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/storage/FileStorageService.java" \
  "$repo/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/storage/S3FileStorage.java" \
  "$repo/server/src/test/java/com/shenzhenenergy/newplatform/knowledge/migration/S3ConditionalMigrationProbe.java" \
  "$repo/server/src/test/java/com/shenzhenenergy/newplatform/knowledge/migration/MigrationFileProbe.java"
"$JAVA_HOME/bin/java" --add-modules jdk.httpserver -Djava.io.tmpdir="$output/tmp" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.knowledge.migration.S3ConditionalMigrationProbe "$output" > "$output/s3-probe.log" 2>&1
"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$output/tmp" -cp "$output/classes:$classpath" \
  com.shenzhenenergy.newplatform.knowledge.migration.MigrationFileProbe > "$output/database-probe.log" 2>&1
cat "$output/s3-probe.log" "$output/database-probe.log"
