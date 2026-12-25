#!/usr/bin/env bash
# 为项目脚本选择并校验 JDK 21；请在脚本中使用 source 加载。
if [[ -n "${NEWPLATFORM_JAVA_HOME:-}" ]]; then
  export JAVA_HOME="$NEWPLATFORM_JAVA_HOME"
elif [[ -x /usr/libexec/java_home ]]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || true)"
fi

if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" ]]; then
  printf '%s\n' '本项目要求 JDK 21；未找到可用 JAVA_HOME，请设置 NEWPLATFORM_JAVA_HOME。' >&2
  return 2 2>/dev/null || exit 2
fi

java_major="$("$JAVA_HOME/bin/java" -version 2>&1 | sed -n '1s/.*version "\([0-9]*\).*/\1/p')"
if [[ "$java_major" != "21" ]]; then
  printf '本项目要求 JDK 21，当前 JAVA_HOME 为 %s（Java %s）。请设置 NEWPLATFORM_JAVA_HOME。\n' "$JAVA_HOME" "${java_major:-未知}" >&2
  return 2 2>/dev/null || exit 2
fi

export PATH="$JAVA_HOME/bin:$PATH"
