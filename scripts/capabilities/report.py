#!/usr/bin/env python3
"""固定示例入口：JSON参数生成CSV及可用Word打开的HTML报告，不执行参数中的代码。"""
import csv
import html
import json
from pathlib import Path
import sys
import zipfile
import xml.etree.ElementTree as ET


def main():
    """读取平台参数数组的唯一JSON参数，在运行工作目录生成真实成果清单。"""
    arguments = json.loads(sys.argv[1])
    title = arguments.get('title', '统计报告')
    rows = arguments['rows']
    columns = arguments.get('columns') or list(dict.fromkeys(key for row in rows for key in row))
    with Path('report.csv').open('w', encoding='utf-8-sig', newline='') as stream:
        writer = csv.writer(stream)
        writer.writerow(columns)
        for row in rows:
            # 防止CSV单元格被电子表格解释为外部公式，保持原值文本语义。
            values = [str(row.get(column, '')) for column in columns]
            writer.writerow(["'" + value if value[:1] in ('=', '+', '-', '@') else value for value in values])
    header = ''.join('<th>' + html.escape(column) + '</th>' for column in columns)
    body = ''.join('<tr>' + ''.join('<td>' + html.escape(str(row.get(column, ''))) + '</td>' for column in columns) + '</tr>' for row in rows)
    document = '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>' + html.escape(title) + '</title><style>body{font:14px sans-serif;margin:40px}table{border-collapse:collapse}th,td{border:1px solid #999;padding:8px}</style><h1>' + html.escape(title) + '</h1><p>记录数：' + str(len(rows)) + '</p><table><thead><tr>' + header + '</tr></thead><tbody>' + body + '</tbody></table></html>'
    Path('report.html').write_text(document, encoding='utf-8')
    # 标准OOXML文档，不把HTML内容伪装为.docx；包内每个XML均使用标准命名空间。
    ns = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main'
    document_xml = ET.Element('{' + ns + '}document')
    word_body = ET.SubElement(document_xml, '{' + ns + '}body')
    for paragraph in (title, '记录数：' + str(len(rows))):
        p = ET.SubElement(word_body, '{' + ns + '}p')
        run = ET.SubElement(p, '{' + ns + '}r')
        ET.SubElement(run, '{' + ns + '}t').text = paragraph
    table = ET.SubElement(word_body, '{' + ns + '}tbl')
    for values in [columns] + [[str(row.get(column, '')) for column in columns] for row in rows]:
        tr = ET.SubElement(table, '{' + ns + '}tr')
        for value in values:
            tc = ET.SubElement(tr, '{' + ns + '}tc')
            paragraph = ET.SubElement(tc, '{' + ns + '}p')
            run = ET.SubElement(paragraph, '{' + ns + '}r')
            ET.SubElement(run, '{' + ns + '}t').text = value
    with zipfile.ZipFile('report.docx', 'w', zipfile.ZIP_DEFLATED) as package:
        package.writestr('[Content_Types].xml', '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
        package.writestr('_rels/.rels', '<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
        package.writestr('word/document.xml', ET.tostring(document_xml, encoding='utf-8', xml_declaration=True))
    print(json.dumps({'rowCount': len(rows), 'artifacts': [{'path': 'report.csv', 'name': title + '.csv', 'mimeType': 'text/csv'}, {'path': 'report.html', 'name': title + '.html', 'mimeType': 'text/html'}, {'path': 'report.docx', 'name': title + '.docx', 'mimeType': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document'}]}, ensure_ascii=False))


if __name__ == '__main__':
    main()
