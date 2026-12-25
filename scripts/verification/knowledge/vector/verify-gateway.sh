#!/usr/bin/env bash
# 重新编译当前生产网关，真实loopback HTTP探针；仅写独立证据，不访问业务服务。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
mode="${1:-green}"
case "$mode" in green|legacy) ;; *) printf '%s\n' '用法: bash verify-gateway.sh [green|legacy]' >&2; exit 2 ;; esac
output="${VECTOR_GATEWAY_EVIDENCE_DIR:-$root/evidence/knowledge-pg-es-20261105/gateway/$mode}"
mkdir -p "$output/classes" "$output/dependencies" "$output/temporary"
cat > "$output/logback.xml" <<'XML'
<configuration>
  <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
    <encoder><pattern>%level %logger - %msg%n</pattern></encoder>
  </appender>
  <!-- 打包依赖的macOS原生DNS库架构不匹配，与loopback探针无关。旧网关RED不输出下游异常正文。 -->
  <logger name="io.netty.resolver.dns.DnsServerAddressStreamProviders" level="OFF"/>
  <logger name="com.shenzhenenergy.newplatform.knowledge.QdrantGateway" level="OFF"/>
  <root level="WARN"><appender-ref ref="CONSOLE"/></root>
</configuration>
XML
"$jdk/bin/java" -version 2>&1 | tee "$output/java-version.log"
/usr/bin/python3 - "$output" <<'PY'
import pathlib,sys,zipfile
output=pathlib.Path(sys.argv[1]).resolve()
paths=[]
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            target=output/'dependencies'/pathlib.PurePosixPath(name).name
            if not target.exists(): target.write_bytes(jar.read(name))
            paths.append(str(target))
(output/'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
sources=(server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeVectorSettings.java
    scripts/verification/knowledge/vector/VectorGatewayProbe.java)
if [[ "$mode" == green ]]; then
    sources+=(server/src/main/java/com/shenzhenenergy/newplatform/knowledge/VectorStoreGateway.java
        scripts/verification/knowledge/vector/PgEsGatewayProbe.java)
    if [[ -f server/src/main/java/com/shenzhenenergy/newplatform/knowledge/PostgresVectorStore.java ]]; then
        sources+=(server/src/main/java/com/shenzhenenergy/newplatform/knowledge/PostgresVectorStore.java)
    fi
fi
/usr/bin/python3 - "$output" "$mode" "${sources[@]}" <<'PY'
import hashlib,json,pathlib,subprocess,sys
o=pathlib.Path(sys.argv[1])
paths=sys.argv[3:]+['server/src/main/java/com/shenzhenenergy/newplatform/knowledge/QdrantGateway.java']
(o/'sources.json').write_text(json.dumps({'mode':sys.argv[2],'cwd':str(pathlib.Path.cwd()),
    'head':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
    'sources':{p:hashlib.sha256(pathlib.Path(p).read_bytes()).hexdigest() for p in paths}},indent=2)+'\n')
PY
"$jdk/bin/javac" -encoding UTF-8 --release 21 -cp "$classpath" -sourcepath server/src/main/java \
    -d "$output/classes" "${sources[@]}" 2>&1 | tee "$output/compile.log"
set +e
"$jdk/bin/java" -Djava.io.tmpdir="$output/temporary" -Dlogback.configurationFile="$output/logback.xml" -cp "$output/classes:$classpath" \
    com.shenzhenenergy.newplatform.knowledge.VectorGatewayProbe "$mode" 2>&1 | tee "$output/probe.log"
status=${PIPESTATUS[0]}
if [[ "$status" == 0 && "$mode" == green ]]; then
    "$jdk/bin/java" -Djava.io.tmpdir="$output/temporary" -Dlogback.configurationFile="$output/logback.xml" -cp "$output/classes:$classpath" \
        com.shenzhenenergy.newplatform.knowledge.PgEsGatewayProbe 2>&1 | tee "$output/pg-es-probe.log"
    status=${PIPESTATUS[0]}
fi
set -e
printf 'probe_exit=%s\n' "$status" | tee "$output/result.log"
exit "$status"
