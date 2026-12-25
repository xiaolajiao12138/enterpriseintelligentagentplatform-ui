#!/usr/bin/env bash
# 金属识读无服务检查：仅写自有临时目录，不调用真实模型、数据库或外部HTTP。
set -euo pipefail
root="$(cd "$(dirname "$0")/../../../.." && pwd)"
cd "$root"
jdk="${NEWPLATFORM_JAVA_HOME:-$(/usr/libexec/java_home -v 21)}"
output="${METAL_PARSER_EVIDENCE_DIR:-$(mktemp -d /tmp/newplatform-metal-parser.XXXXXX)}"
mkdir -p "$output/classes" "$output/baselineclasses" "$output/dependencies" "$output/fixtures" "$output/temporary" "$output/fontcache"
output="$(cd "$output" && pwd)"
"$jdk/bin/java" -version > "$output/java-version.log" 2>&1
if [[ "$("$jdk/bin/javac" -version 2>&1)" != "javac 21"* ]]; then
    printf '%s\n' '金属识读检查要求JDK21，请设置NEWPLATFORM_JAVA_HOME。' >&2
    exit 2
fi
/usr/bin/python3 - "$output" <<'PY'
import hashlib, json, pathlib, subprocess, sys, zipfile
output = pathlib.Path(sys.argv[1]).resolve()
paths = []
with zipfile.ZipFile('server/target/newplatform-server-1.0.0.jar') as jar:
    for name in jar.namelist():
        if name.startswith('BOOT-INF/classes/') and not name.endswith('/'):
            path = output / 'baselineclasses' / name[len('BOOT-INF/classes/'):]
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(jar.read(name))
        if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):
            path = output / 'dependencies' / pathlib.PurePosixPath(name).name
            path.write_bytes(jar.read(name))
            paths.append(str(path))
(output / 'dependencies.classpath').write_text(':'.join(paths))
files = [*(pathlib.Path('server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal') / (name + '.java')
           for name in ['DrawingPrompts', 'DrawingImagePreprocessor', 'DrawingReportSupport', 'RegionPdfRenderer', 'MetalDrawingParser']),
         *pathlib.Path('server/src/main/resources/prompts/mims-drawing/v1').glob('*.txt'),
         pathlib.Path('server/src/main/java/com/shenzhenenergy/newplatform/capabilities/ModelService.java'),
         pathlib.Path('scripts/verification/knowledge/metal/MetalDrawingParserProbe.java')]
(output / 'sources.json').write_text(json.dumps({
    'cwd': str(pathlib.Path.cwd()), 'head': subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip(),
    'sources': {str(p): hashlib.sha256(p.read_bytes()).hexdigest() for p in files}
}, indent=2) + '\n')
PY
classpath="$output/baselineclasses:$(cat "$output/dependencies.classpath")"
cd "$output"
"$jdk/bin/javac" -encoding UTF-8 --release 21 -cp "$classpath" -d "$output/classes" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal/DrawingPrompts.java" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal/DrawingImagePreprocessor.java" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal/DrawingReportSupport.java" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal/RegionPdfRenderer.java" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/knowledge/metal/MetalDrawingParser.java" \
    "$root/server/src/main/java/com/shenzhenenergy/newplatform/capabilities/ModelService.java" \
    "$root/scripts/verification/knowledge/metal/MetalDrawingParserProbe.java" 2>&1 | tee "$output/compile.log"
cd "$root"
"$jdk/bin/java" -Djava.awt.headless=true -Djava.io.tmpdir="$output/temporary" -Dpdfbox.fontcache="$output/fontcache" \
    -cp "$output/classes:$root/server/src/main/resources:$classpath" \
    com.shenzhenenergy.newplatform.knowledge.metal.MetalDrawingParserProbe "$output/fixtures" 2>&1 | tee "$output/probe.log"
printf 'METAL_PARSER_VERIFY_PASSED evidence=%s\n' "$output"
