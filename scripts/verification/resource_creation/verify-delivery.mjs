import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile, writeFile, stat } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const evidence = path.join(root, 'evidence/resource-creation/dev-handoff-01')
const hash = bytes => createHash('sha256').update(bytes).digest('hex')
let checks = 0
const check = (value, label) => { assert.ok(value, label); checks++ }
const git = (...argumentsList) => execFileSync('git', argumentsList, { cwd: root, encoding: 'utf8' })
check(git('rev-parse', 'HEAD').trim() === 'c1ae4d20a6e044aee2094cb7b178e53e57fd4a1f', 'BASE_COMMIT')
check(git('branch', '--show-current').trim() === 'hifox-agent/tong-chou-guan-kong-zhu-shou/951c3700-4525-46a1-a3ee-5cd3fc41695c', 'BRANCH_PRESERVED')
for (const [name, size, expected] of [
  ['01-需求文档.md', 57506, '7d0e5feaba1aea7f2c5d05297202f3db882e3178a928f6efba4b4c61681c0946'],
  ['02-实施计划.md', 111937, '37d257e8d82cb1a379878f96ede2fcfcc145932a80ef2f585d7333957227a60b'],
]) {
  const bytes = await readFile(path.join(root, 'docs/对话式资源创建', name))
  check(bytes.length === size && hash(bytes) === expected, `FROZEN_INPUT ${name}`)
}
const editedShared = new Set(['README.md', 'docs/README.md', 'docs/API.md', 'docs/ARCHITECTURE.md', 'docs/DEVELOPMENT.md', 'docs/DEPLOYMENT.md', 'docs/CHANGELOG.md', 'docs/standards/backend/data-migration.md'])
const hashes = text => text.trim().split('\n').map(line => line.match(/^([a-f0-9]{64})  (.+)$/)).filter(Boolean).map(match => ({ hash: match[1], file: match[2] }))
const initialTracked = hashes(await readFile(path.join(evidence, 'initial-files.sha256'), 'utf8'))
const initialUntracked = hashes(await readFile(path.join(evidence, 'initial-untracked.sha256'), 'utf8'))
const agents = initialTracked.find(entry => entry.file === 'AGENTS.md')
check(hash(await readFile(path.join(root, 'AGENTS.md'))) === agents.hash, 'INITIAL_AGENTS_PRESERVED')
for (const entry of initialUntracked.filter(entry => !editedShared.has(entry.file))) check(hash(await readFile(path.join(root, entry.file))) === entry.hash, `INITIAL_SHARED_PRESERVED ${entry.file}`)
const matrix = await readFile(path.join(root, 'docs/对话式资源创建/04-验证与输入清单.md'), 'utf8')
for (const [prefix, count] of [['FR', 23], ['AC', 24], ['BR', 12], ['M', 10], ['RC', 7]]) {
  const found = [...matrix.matchAll(new RegExp(`^\\| (${prefix}-\\d{2}) \\|`, 'gm'))].map(match => match[1])
  check(found.length === count && new Set(found).size === count, `MATRIX ${prefix}`)
  for (let index = 1; index <= count; index++) check(found.includes(`${prefix}-${String(index).padStart(2, '0')}`), `MATRIX_NUMBER ${prefix}-${index}`)
}
const documents = [...editedShared].filter(file => file.endsWith('.md')).concat(['docs/对话式资源创建/03-实施记录.md', 'docs/对话式资源创建/04-验证与输入清单.md'])
for (const file of documents) {
  const text = await readFile(path.join(root, file), 'utf8')
  for (const match of text.matchAll(/\]\(([^)\s]+)\)/g)) {
    const target = match[1].split('#')[0]
    if (!target || /^[a-z][a-z0-9+.-]*:/i.test(target)) continue
    check((await stat(path.resolve(root, path.dirname(file), decodeURIComponent(target)))).isFile(), `LINK ${file} -> ${target}`)
  }
}
const manifest = JSON.parse(await readFile(path.join(root, 'docs/对话式资源创建/integration-inputs.manifest.json'), 'utf8'))
for (const name of ['businessDatabaseAccessOrWrites', 'applyDdl', 'businessServiceStartStop', 'realModelOrPaidBusinessCalls', 'gitCommitPushBranchChange']) check(manifest.authorizations[name] === false, `AUTHORIZATION_BOUNDARY ${name}`)
check(manifest.inputs.length === 11 && manifest.inputs.every(input => input.status === 'MISSING'), 'REAL_INPUTS_NOT_FABRICATED')
const dependencyReport = JSON.parse(await readFile(path.join(evidence, 'dependency-integrity.json'), 'utf8'))
check(dependencyReport.lockSha256 === hash(await readFile(path.join(root, 'web/package-lock.json'))), 'DEPENDENCY_REPORT_MATCHES_CURRENT_LOCK')
check(dependencyReport.packages === 127 && dependencyReport.added === 14 && dependencyReport.baselineVersionsUnchanged, 'ALL_LOCKED_TARBALLS_VERIFIED')
const sourceRoot = path.join(root, 'server/src/main/resources/protocol/resource-creation')
const sources = JSON.parse(await readFile(path.join(sourceRoot, 'sources.lock.json'), 'utf8'))
for (const source of sources.sources) check(hash(await readFile(path.join(sourceRoot, source.localPath))) === source.sha256, `OFFICIAL_SOURCE ${source.localPath}`)
const tracked = git('diff', '--name-only', '-z').split('\0').filter(Boolean)
const untracked = git('ls-files', '--others', '--exclude-standard', '-z').split('\0').filter(Boolean)
const files = [...new Set([...tracked.filter(file => file !== 'AGENTS.md'), ...untracked.filter(file => !initialUntracked.some(entry => entry.file === file) || editedShared.has(file))])].sort()
const entries = []
for (const file of files) {
  const bytes = await readFile(path.join(root, file))
  const text = bytes.toString('utf8')
  check(!/-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9]{24,}/.test(text), `OBVIOUS_SECRET_PATTERN ${file}`)
  for (const [lineNumber, line] of text.split('\n').entries()) check(!/[\t ]+$/.test(line), `TRAILING_WHITESPACE ${file}:${lineNumber + 1}`)
  entries.push({ file, bytes: bytes.length, sha256: hash(bytes), initialSharedDocument: editedShared.has(file), initialSha256: [...initialTracked, ...initialUntracked].find(entry => entry.file === file)?.hash ?? null })
}
git('diff', '--check')
const report = { checkedAt: new Date().toISOString(), checks, baseCommit: git('rev-parse', 'HEAD').trim(), branch: git('branch', '--show-current').trim(), files: entries, limitations: ['未启动业务应用', '未访问数据库', '未执行005', '未运行真实浏览器/模型', '源码模式扫描不是完整安全审计'] }
await writeFile(path.join(evidence, 'delivery-static.json'), `${JSON.stringify(report, null, 2)}\n`)
console.log(`RESOURCE_CREATION_DELIVERY_PASSED checks=${checks} files=${files.length} frozen=UNCHANGED initialShared=PROTECTED`)
