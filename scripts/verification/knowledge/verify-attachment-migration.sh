#!/usr/bin/env bash
# 对当前打包产物和 Maven 测试类运行附件迁移专项探针。
set -euo pipefail
repo=$(cd "$(dirname "$0")/../../.." && pwd)
cd "$repo"
source "$repo/scripts/java21-env.sh"
probe_dir=$(mktemp -d "${TMPDIR:-/tmp}/attachment-migration-probes.XXXXXX")
trap 'rm -rf -- "$probe_dir"' EXIT
jar_path="$repo/server/target/newplatform-server-1.0.0.jar"
unzip -q "$jar_path" 'BOOT-INF/lib/*' 'BOOT-INF/classes/*' -d "$probe_dir"
mkdir "$probe_dir/tmp"
classpath="$repo/server/target/test-classes:$probe_dir/BOOT-INF/classes:$probe_dir/BOOT-INF/lib/*"
for probe in GimsAttachmentCollectorProbe MimsAttachmentProbe AttachmentLedgerProbe MigrationFileProbe \
             ScheduledAttachmentProbe AttachmentAutomationResourcesProbe AttachmentTargetModelProbe; do
  "$JAVA_HOME/bin/java" -Djava.io.tmpdir="$probe_dir/tmp" -cp "$classpath" "com.shenzhenenergy.newplatform.knowledge.migration.$probe"
done
"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$probe_dir/tmp" -cp "$classpath" com.shenzhenenergy.newplatform.assets.AttachmentModelResourceProbe
"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$probe_dir/tmp" -cp "$classpath" com.shenzhenenergy.newplatform.integration.gims.GimsWireProbe
"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$probe_dir/tmp" -cp "$classpath" com.shenzhenenergy.newplatform.knowledge.KnowledgeMigrationIndexingProbe "$probe_dir/tmp"
mkdir "$probe_dir/schedule-classes"
"$JAVA_HOME/bin/javac" --release 21 -encoding UTF-8 -cp "$classpath" -d "$probe_dir/schedule-classes" \
  scripts/verification/runtime/SystemScheduleProbe.java
"$JAVA_HOME/bin/java" -Djava.io.tmpdir="$probe_dir/tmp" -cp "$probe_dir/schedule-classes:$classpath" \
  com.shenzhenenergy.newplatform.runtime.SystemScheduleProbe
