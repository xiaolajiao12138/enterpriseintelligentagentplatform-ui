#!/usr/bin/env bash
# 当前解析/分块源码的无服务探针；仅写专属证据目录，不访问模型、网络或数据库。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
mode="${1:-green}"
case "$mode" in green|legacy) ;; *) printf '%s\n' '用法: bash verify-chunking.sh [green|legacy]' >&2; exit 2 ;; esac
output="${KNOWLEDGE_CHUNKING_EVIDENCE_DIR:-$root/evidence/knowledge-chunking-20261105/algorithms/$mode}"
mkdir -p "$output/classes" "$output/dependencies" "$output/fixtures" "$output/temporary" "$output/fontcache"
"$jdk/bin/java" -version 2>&1 | tee "$output/java-version.log"
if [[ "$("$jdk/bin/javac" -version 2>&1)" != "javac 21"* ]]; then
    printf '%s\n' '分块验证要求JDK 21，请设置NEWPLATFORM_JAVA_HOME。' >&2
    exit 2
fi
/usr/bin/python3 - "$output" <<'PY'
import pathlib, sys, zipfile
output = pathlib.Path(sys.argv[1]).resolve()
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            if not path.exists():
                path.write_bytes(jar.read(name))
            paths.append(str(path))
(output / 'dependencies.classpath').write_text(':'.join(paths))
PY
classpath="server/target/classes:$(cat "$output/dependencies.classpath")"
chunker="server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DocumentChunker.java"
parser="server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DocumentParser.java"
if [[ "$mode" == legacy ]]; then
    mkdir -p "$output/baseline"
    cp scripts/verification/knowledge/chunking/LegacyDocumentChunker.java.fixture "$output/baseline/DocumentChunker.java"
    chunker="$output/baseline/DocumentChunker.java"
    # 仅用于当前变更的RED：HEAD仍为改造前版本时，核验旧Tika路径未保留标题。
    git show HEAD:server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DocumentParser.java > "$output/baseline/DocumentParser.java"
    parser="$output/baseline/DocumentParser.java"
fi
sources=(
    server/src/main/java/com/shenzhenenergy/newplatform/core/ApiException.java
    server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeTypes.java
    "$parser"
    "$chunker"
    scripts/verification/knowledge/chunking/ChunkingProbe.java
)
if [[ -f scripts/verification/knowledge/chunking/ParserProbe.java ]]; then
    sources+=(scripts/verification/knowledge/chunking/ParserProbe.java)
fi
/usr/bin/python3 - "$output" "$mode" "${sources[@]}" <<'PY'
import hashlib, json, pathlib, subprocess, sys
output, mode = pathlib.Path(sys.argv[1]), sys.argv[2]
data = {'mode': mode, 'cwd': str(pathlib.Path.cwd()),
        'head': subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
        'sources': {path: hashlib.sha256(pathlib.Path(path).read_bytes()).hexdigest() for path in sys.argv[3:]}}
(output / 'sources.json').write_text(json.dumps(data, indent=2) + '\n')
PY
"$jdk/bin/javac" -encoding UTF-8 --release 21 -cp "$classpath" -sourcepath server/src/main/java \
    -d "$output/classes" "${sources[@]}" 2>&1 | tee "$output/compile.log"
set +e
"$jdk/bin/java" -Djava.io.tmpdir="$output/temporary" -Dpdfbox.fontcache="$output/fontcache" \
    -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.knowledge.ChunkingProbe 2>&1 | tee "$output/chunking.log"
chunking_status=${PIPESTATUS[0]}
parser_status=0
if [[ -f scripts/verification/knowledge/chunking/ParserProbe.java ]]; then
    "$jdk/bin/java" -Djava.io.tmpdir="$output/temporary" -Dpdfbox.fontcache="$output/fontcache" \
        -cp "$output/classes:$classpath" com.shenzhenenergy.newplatform.knowledge.ParserProbe "$output/fixtures" 2>&1 | tee "$output/parser.log"
    parser_status=${PIPESTATUS[0]}
fi
set -e
printf 'chunking_exit=%s parser_exit=%s\n' "$chunking_status" "$parser_status" | tee "$output/result.log"
if [[ "$chunking_status" != 0 || "$parser_status" != 0 ]]; then exit 1; fi
