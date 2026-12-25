#!/usr/bin/env bash
# 构建独立平台，Maven/npm缓存和所有日志限定newplatform。
set -euo pipefail
platform_root="$(cd "$(dirname "$0")/.." && pwd)"
source "$platform_root/scripts/java21-env.sh"
export PATH="$JAVA_HOME/bin:/usr/bin:/bin:/usr/sbin:/sbin:/opt/homebrew/bin:$PATH"
mkdir -p "$platform_root/evidence/build" "$platform_root/.cache/npm" "$platform_root/runtime/tmp"
export TMPDIR="$platform_root/runtime/tmp"
cd "$platform_root/server"
# 关系模型移除旧类/XML后先清理本模块target，避免旧@Service被残留打包。
maven_args=(-Dmaven.repo.local="$platform_root/.cache/m2" -Dmaven.test.skip=true clean package)
# 本机镜像配置仅作可选加速；干净源码目录也可使用Maven自身的默认配置构建。
if [[ -f "$platform_root/.cache/settings.xml" ]]; then maven_args=(-s "$platform_root/.cache/settings.xml" "${maven_args[@]}"); fi
mvn "${maven_args[@]}" > "$platform_root/evidence/build/server.log" 2>&1
cd "$platform_root/web"
npm --cache "$platform_root/.cache/npm" ci > "$platform_root/evidence/build/web-install.log" 2>&1
npm run build > "$platform_root/evidence/build/web.log" 2>&1
printf 'NEWPLATFORM_BUILD_PASSED\n'
