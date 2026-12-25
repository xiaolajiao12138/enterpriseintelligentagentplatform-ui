// 仅核验本任务SFC与上传纯逻辑，不启动服务、写数据库或创建全局构建缓存。
import fs from 'node:fs'
import path from 'node:path'
import { createRequire } from 'node:module'
import crypto from 'node:crypto'
const root = process.cwd(), require = createRequire(path.join(root, 'web/package.json'))
const { parse, compileScript, compileTemplate } = require('@vue/compiler-sfc'), ts = require('typescript')
const checks = [], hashes = {}
function check(name, condition) { checks.push({ name, passed: !!condition }); if (!condition) throw new Error(name) }
for (const name of ['Knowledge', 'Graphs', 'Files']) {
  const file = `web/src/views/${name}View.vue`, source = fs.readFileSync(file, 'utf8')
  hashes[file] = crypto.createHash('sha256').update(source).digest('hex')
  const parsed = parse(source, { filename: file }); check(`${name}-SFC-parse`, !parsed.errors.length)
  const script = compileScript(parsed.descriptor, { id: name })
  const template = compileTemplate({ source: parsed.descriptor.template.content, filename: file, id: name, compilerOptions: { bindingMetadata: script.bindings } })
  check(`${name}-template-compile`, !template.errors.length)
  const result = ts.transpileModule(script.content, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext }, reportDiagnostics: true })
  check(`${name}-script-transpile`, !result.diagnostics?.length)
}
const file = 'web/src/lib/knowledgeUploads.ts', source = fs.readFileSync(file, 'utf8')
hashes[file] = crypto.createHash('sha256').update(source).digest('hex')
const compiled = ts.transpileModule(source, { compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.ESNext } }).outputText.replace(/import \{ ApiError \} from '.\/api';/, 'class ApiError extends Error { constructor(status, code, message) { super(message); } }')
const { uploadKnowledgeSelection } = await import(`data:text/javascript;base64,${Buffer.from(compiled).toString('base64')}`)
const requests = []
// 合成XHR只用于验证逐项调度、目录元数据和失败继续，不冒充真实HTTP上传验收。
globalThis.XMLHttpRequest = class {
  upload = {}; open(method, url) { this.url = url } send(form) {
    const index = requests.length; requests.push({ url: this.url, form })
    this.upload.onprogress?.({ lengthComputable: true, loaded: 5, total: 10 })
    this.status = index === 1 ? 413 : 200
    this.responseText = JSON.stringify(index === 1 ? { code: 'VALIDATION_FAILED', message: 'synthetic size failure' } : { id: `file-${index}`, name: 'synthetic' })
    queueMicrotask(() => this.onload())
  }
}
const makeFile = (name, relative = '') => { const file = new Blob(['synthetic']); Object.defineProperties(file, { name: { value: name }, webkitRelativePath: { value: relative } }); return file }
const items = [], submitted = []
const result = await uploadKnowledgeSelection([makeFile('a.txt', 'Folder/nested/a.txt'), makeFile('b.txt'), makeFile('c.txt')], 'Personal', items, async stored => { submitted.push(stored.id) })
check('folder-recursive-relative-metadata', new URL(requests[0].url, 'http://local').searchParams.get('relativePath') === 'Personal/Folder/nested/a.txt')
check('directory-multipart-filename-is-basename', requests[0].form.get('file').name === 'a.txt')
check('ordinary-multipart-filenames-preserved', requests[1].form.get('file').name === 'b.txt' && requests[2].form.get('file').name === 'c.txt')
check('per-file-failure-continues', result.succeeded === 2 && result.failed === 1 && requests.length === 3 && submitted.join(',') === 'file-0,file-2')
check('upload-progress-and-failure-visible', items[0].progress === 100 && items[1].status === '失败' && !!items[1].error && items[2].progress === 100)
const retained = []
await uploadKnowledgeSelection([makeFile('a.txt')], '', retained, async () => { throw new Error('synthetic ingestion rejection') })
check('ingestion-rejection-preserves-file-reference', retained[0].status === '失败' && !!retained[0].fileId)
const unicodeItems = []
await uploadKnowledgeSelection([makeFile('中文 空格.txt', '资料/nested/中文 空格.txt')], '父目录', unicodeItems)
const unicodeRequest = requests.at(-1)
check('unicode-basename-content-and-directory-metadata-preserved', unicodeRequest.form.get('file').name === '中文 空格.txt' && await unicodeRequest.form.get('file').text() === 'synthetic' && new URL(unicodeRequest.url, 'http://local').searchParams.get('relativePath') === '父目录/资料/nested/中文 空格.txt')
fs.writeFileSync(path.join(root, 'evidence/gaps/knowledge/frontend.json'), JSON.stringify({ checks, sourceSha256: hashes, boundary: 'SFC compilation and mocked transport scheduling; no live browser or server' }, null, 2) + '\n')
console.log(`KNOWLEDGE_FRONTEND_PASSED checks=${checks.length}`)
