#!/usr/bin/env python3
"""离线验证固定报告脚本真实输出，仅写evidence/capabilities/report-smoke。"""
from pathlib import Path
import csv
import json
import subprocess
import xml.etree.ElementTree as ET
import zipfile


def main():
    """验证脚本退出、成果数、CSV安全文本、HTML转义和DOCX标准包结构。"""
    root = Path(__file__).resolve().parents[2]
    output = root / 'evidence/capabilities/report-smoke'
    output.mkdir(parents=True, exist_ok=True)
    arguments = {'title': '能力验收报告', 'columns': ['名称', '金额', '备注'], 'rows': [
        {'名称': '项目A', '金额': 12.5, '备注': '=1+1'},
        {'名称': '项目B', '金额': 0, '备注': '<script>x</script>'}]}
    result = subprocess.run(['/usr/bin/python3', str(root / 'scripts/capabilities/report.py'), json.dumps(arguments, ensure_ascii=False)], cwd=output, capture_output=True, text=True, check=True)
    manifest = json.loads(result.stdout)
    assert manifest['rowCount'] == 2 and len(manifest['artifacts']) == 3
    with (output / 'report.csv').open(encoding='utf-8-sig') as stream:
        rows = list(csv.reader(stream))
        assert rows[1][2] == "'=1+1"
    document_html = (output / 'report.html').read_text()
    assert '&lt;script&gt;x&lt;/script&gt;' in document_html and '<script>x</script>' not in document_html
    with zipfile.ZipFile(output / 'report.docx') as package:
        assert package.testzip() is None
        for name in package.namelist():
            ET.fromstring(package.read(name))
        xml = ET.fromstring(package.read('word/document.xml'))
        assert '项目A' in ''.join(xml.itertext())
    (output / 'stdout.json').write_text(result.stdout)
    message = 'CAPABILITY_REPORT_SMOKE_PASSED: rowCount=2, artifacts=3, CSV/HTML/DOCX integrity verified; scriptExit=' + str(result.returncode)
    (output / 'verification.log').write_text(message + '\n')
    print(message)


if __name__ == '__main__':
    main()
