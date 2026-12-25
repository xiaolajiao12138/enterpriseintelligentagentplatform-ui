#!/usr/bin/env bash
# 仅合成数据、内存HTTP和事务替身，不启动业务服务、不连接业务库。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
java_home="${NEWPLATFORM_JAVA_HOME:-${JAVA_HOME:-}}"
if [[ ! -x "$java_home/bin/javac" ]]; then printf '%s\n' '请设置 NEWPLATFORM_JAVA_HOME 指向 JDK 21。' >&2; exit 2; fi
output="${EXTERNAL_AUTH_EVIDENCE_DIR:-$root/evidence/external-auth-20261111}"
mkdir -p "$output/classes"
python3 - "$output" <<'PY'
import pathlib,sys,zipfile
output=pathlib.Path(sys.argv[1]); paths=[]
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
 for name in jar.namelist():
  if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
   target=output/'dependencies'/pathlib.PurePosixPath(name).name
   target.parent.mkdir(parents=True,exist_ok=True);target.write_bytes(jar.read(name));paths.append(str(target))
(output/'classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/classpath")"
"$java_home/bin/javac" --release 21 -encoding UTF-8 -cp "$classpath" -d "$output/classes" scripts/verification/identity/external-auth/ExternalAuthProbe.java
"$java_home/bin/java" -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.identity.externalauth.ExternalAuthProbe | tee "$output/probe.log"
