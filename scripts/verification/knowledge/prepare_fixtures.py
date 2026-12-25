#!/usr/bin/env python3
"""生成纯合成的知识验收材料；优先使用Codex自带文档库，不下载或安装依赖。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[3]
OUTPUT = ROOT / 'runtime/fixtures/knowledge'
BUNDLED = Path('/Users/star/.cache/codex-runtimes/codex-primary-runtime/dependencies/python/bin/python3')
TEXT = ('accept-know 合成验收材料\n深圳能源集团 owns 南山发电厂。南山发电厂位于深圳市。'
        '深圳能源集团与南山发电厂之间的关系是所属。南山发电厂与深圳市之间的关系是位于。'
        '本材料仅为平台知识检索与图谱验收构造，不包含实际业务数据。\n')


def render():
    """使用成熟库生成可打开的Office/PDF/图片样例，模板内容完全确定。"""
    from docx import Document
    from openpyxl import Workbook
    from pptx import Presentation
    from pptx.util import Inches
    from reportlab.pdfgen import canvas
    from PIL import Image, ImageDraw
    OUTPUT.mkdir(parents=True, exist_ok=True)
    for extension in ('txt', 'md'):
        (OUTPUT / ('accept-know.' + extension)).write_text(TEXT, encoding='utf-8')
    (OUTPUT / 'accept-know.csv').write_text('entity,relation,target\nShenzhen Energy,owns,Nanshan Power Plant\nNanshan Power Plant,located_in,Shenzhen\n', encoding='utf-8')
    (OUTPUT / 'accept-know.html').write_text('<!doctype html><html><head><meta charset="utf-8"><title>accept-know</title></head><body><h1>accept-know synthetic artifact</h1><p>Shenzhen Energy owns Nanshan Power Plant.</p></body></html>', encoding='utf-8')
    document = Document()
    document.add_heading('accept-know', 0)
    document.add_paragraph(TEXT)
    document.add_table(rows=2, cols=2).cell(0, 0).text = 'synthetic knowledge'
    document.save(OUTPUT / 'accept-know.docx')
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = 'accept-know'
    sheet.append(['entity', 'relation', 'target'])
    sheet.append(['Shenzhen Energy', 'owns', 'Nanshan Power Plant'])
    sheet.append(['Nanshan Power Plant', 'located_in', 'Shenzhen'])
    workbook.save(OUTPUT / 'accept-know.xlsx')
    deck = Presentation()
    slide = deck.slides.add_slide(deck.slide_layouts[5])
    slide.shapes.title.text = 'accept-know synthetic knowledge'
    box = slide.shapes.add_textbox(Inches(1), Inches(2), Inches(8), Inches(2))
    box.text_frame.text = 'Shenzhen Energy owns Nanshan Power Plant. Nanshan Power Plant is located in Shenzhen.'
    deck.save(OUTPUT / 'accept-know.pptx')
    pdf = canvas.Canvas(str(OUTPUT / 'accept-know.pdf'))
    pdf.drawString(50, 780, 'accept-know synthetic knowledge')
    pdf.drawString(50, 750, 'Shenzhen Energy owns Nanshan Power Plant.')
    pdf.drawString(50, 720, 'Nanshan Power Plant is located in Shenzhen.')
    pdf.showPage()
    pdf.drawString(50, 780, 'Page 2: source version and page citation check.')
    pdf.save()
    image = Image.new('RGB', (900, 250), 'white')
    ImageDraw.Draw(image).text((20, 40), 'accept-know synthetic OCR image: Shenzhen Energy owns Nanshan Power Plant.', fill='black')
    image.save(OUTPUT / 'accept-know.png')
    scanned = canvas.Canvas(str(OUTPUT / 'accept-know-scanned.pdf'))
    scanned.drawImage(str(OUTPUT / 'accept-know.png'), 20, 550, width=550, height=153)
    scanned.save()
    manifest = [{'name': file.name, 'size': file.stat().st_size, 'sha256': hashlib.sha256(file.read_bytes()).hexdigest()}
                for file in sorted(OUTPUT.glob('accept-know.*'))]
    (OUTPUT / 'manifest.json').write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + '\n')
    print('KNOWLEDGE_FIXTURES_PREPARED count=' + str(len(manifest)))


def main():
    """系统Python只编排；有依赖的格式生成在已安装的独立运行时执行。"""
    parser = argparse.ArgumentParser()
    parser.add_argument('--render', action='store_true')
    arguments = parser.parse_args()
    if arguments.render:
        render()
    else:
        if not BUNDLED.is_file():
            raise SystemExit('BLOCKED: bundled document runtime unavailable')
        env = dict(os.environ)
        env['PYTHONDONTWRITEBYTECODE'] = '1'
        subprocess.run([str(BUNDLED), str(Path(__file__).resolve()), '--render'], env=env, check=True)


if __name__ == '__main__':
    main()
