#!/usr/bin/env bash
# 仅临时回环HTTP和合成文件；不启动平台应用、不连接数据库、模型或业务服务。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
source "$root/scripts/java21-env.sh"
jar="$root/server/target/newplatform-server-1.0.0.jar"
output="${FILE_PREVIEW_EVIDENCE_DIR:-$root/evidence/html-watermark-20261201}"
test -f "$jar"
mkdir -p "$output"
probe_dir="$(mktemp -d)"
trap 'rm -rf -- "$probe_dir"' EXIT
unzip -oq "$jar" 'BOOT-INF/classes/*' 'BOOT-INF/lib/*.jar' -d "$probe_dir"
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$probe_dir/BOOT-INF/classes:$probe_dir/BOOT-INF/lib/*" \
  "$root/scripts/verification/knowledge/FilePreviewProbe.java" "$output"
