#!/usr/bin/env bash
# 只执行已构建JAR的离线入口；不会构建、建表、启停业务服务或读取秘密配置文件。
set -euo pipefail

if [[ "${1:-}" == "--help" || "${1:-}" == "-h" ]]; then
  cat <<'USAGE'
用法：scripts/migration/migrate.sh --source-schema newplatform --target-schema newplatform [--phase preflight|import|verify] [--page-size 200] [--retained-fixtures <path>]
默认阶段为preflight，仅做只读预检。import仅写目标类型表和迁移账本；verify只读并输出JSON摘要。
连接环境变量：NEWPLATFORM_DB_URL、NEWPLATFORM_DB_USER、NEWPLATFORM_DB_PASSWORD。
JDBC实例必须为127.0.0.1:5432，数据库为agent_platform或明确命名的newplatform_*隔离库，服务端支持9.2.4/9.2.23。
可用NEWPLATFORM_MIGRATION_JAR指定主代理已构建的JAR；本脚本不自动构建。
--retained-fixtures仅保留清单逐条匹配版本/墓碑/payload摘要的历史合成证据，清单摘要固定在批次中；默认不跳过生产记录。
USAGE
  exit 0
fi

migration_root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
migration_jar="${NEWPLATFORM_MIGRATION_JAR:-${migration_root}/server/target/newplatform-server-1.0.0.jar}"
if [[ ! -f "${migration_jar}" ]]; then
  printf '%s\n' 'MIGRATION_JAR_NOT_FOUND: 请先由主代理完成构建，或设置NEWPLATFORM_MIGRATION_JAR。' >&2
  exit 2
fi
if [[ -n "${JAVA_HOME:-}" ]]; then
  migration_java="${JAVA_HOME}/bin/java"
else
  migration_java="java"
fi
exec "${migration_java}" -Dloader.main=com.shenzhenenergy.newplatform.migration.MigrationCli \
  -cp "${migration_jar}" org.springframework.boot.loader.launch.PropertiesLauncher "$@"
