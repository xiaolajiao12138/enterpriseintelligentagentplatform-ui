#!/usr/bin/env bash
# 默认只访问任务自己的loopback HTTP夹具；live模式仅提交本脚本生成的合成文档。
set -euo pipefail
docling_root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$docling_root"
docling_jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
docling_mode="${1:-offline}"
case "$docling_mode" in offline|persistence|live) ;; *) printf '%s\n' '用法: bash verify.sh [offline|persistence|live]' >&2; exit 2 ;; esac
docling_output="${DOCLING_EVIDENCE_DIR:-$docling_root/evidence/knowledge-docling-20261105/$docling_mode}"
mkdir -p "$docling_output/classes" "$docling_output/dependencies" "$docling_output/fixtures"
/usr/bin/python3 - "$docling_output" "$docling_mode" <<'PY'
import hashlib, json, pathlib, subprocess, sys, zipfile
output = pathlib.Path(sys.argv[1]).resolve()
sources = list(pathlib.Path('scripts/verification/knowledge/docling').glob('*'))
sources += [pathlib.Path('server/src/main/java/com/shenzhenenergy/newplatform') / name for name in (
    'knowledge/KnowledgeDocumentParser.java', 'knowledge/DoclingSettings.java', 'knowledge/DoclingContent.java',
    'knowledge/KnowledgeService.java', 'persistence/knowledge/KnowledgeData.java')]
(output / 'source-state.json').write_text(json.dumps({
    'base': subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
    'mode': sys.argv[2],
    'sha256': {str(path):hashlib.sha256(path.read_bytes()).hexdigest() for path in sources if path.is_file()}
}, ensure_ascii=False, indent=2) + '\n')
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
docling_classpath="server/target/classes:$(<"$docling_output/dependencies.classpath")"
docling_sources=(server/src/main/java/com/shenzhenenergy/newplatform/persistence/knowledge/KnowledgeData.java scripts/verification/knowledge/docling/DoclingPersistenceProbe.java)
if [[ "$docling_mode" != persistence ]]; then
    docling_sources+=(server/src/main/java/com/shenzhenenergy/newplatform/knowledge/KnowledgeDocumentParser.java server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DoclingSettings.java server/src/main/java/com/shenzhenenergy/newplatform/knowledge/DoclingContent.java scripts/verification/knowledge/docling/DoclingProbe.java)
fi
"$docling_jdk/bin/javac" --release 21 -encoding UTF-8 -sourcepath server/src/main/java -cp "$docling_classpath" \
    -d "$docling_output/classes" "${docling_sources[@]}" 2>&1 | tee "$docling_output/compile.log"
"$docling_jdk/bin/java" -cp "$docling_output/classes:$docling_classpath" \
    com.shenzhenenergy.newplatform.knowledge.DoclingPersistenceProbe 2>&1 | tee "$docling_output/persistence.log"
if [[ "$docling_mode" != persistence ]]; then
    "$docling_jdk/bin/java" -Dpdfbox.fontcache="$docling_output/fontcache" -cp "$docling_output/classes:$docling_classpath" \
        com.shenzhenenergy.newplatform.knowledge.DoclingProbe "$docling_mode" "$docling_output/fixtures" 2>&1 | tee "$docling_output/probe.log"
fi
