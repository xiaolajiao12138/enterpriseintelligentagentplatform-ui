import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const root = fileURLToPath(new URL('../../../', import.meta.url))
const lock = JSON.parse(await readFile(path.join(root, 'web/package-lock.json'), 'utf8'))
const baseline = JSON.parse(execFileSync('git', ['show', 'HEAD:web/package-lock.json'], { cwd: root, encoding: 'utf8' }))
const expected = { '@ag-ui/core': '1.0.3', '@ag-ui/client': '1.0.3', rxjs: '7.8.1', zod: '3.25.76' }
for (const [name, version] of Object.entries(expected)) {
  assert.equal(lock.packages[''].dependencies[name], version)
  assert.equal(lock.packages[`node_modules/${name}`].version, version)
}
for (const [location, entry] of Object.entries(baseline.packages).filter(([location]) => location)) {
  assert.equal(lock.packages[location]?.version, entry.version, `UNRELATED_UPGRADE: ${location}`)
  assert.equal(lock.packages[location]?.integrity, entry.integrity, `UNRELATED_INTEGRITY: ${location}`)
}

const rows = Object.entries(lock.packages).filter(([location]) => location)
const result = []
let cursor = 0
async function verifyNext() {
  while (cursor < rows.length) {
    const [location, entry] = rows[cursor++]
    const name = location.split('node_modules/').at(-1)
    assert.ok(entry.resolved && entry.integrity && entry.license, `INCOMPLETE_LOCK: ${location}`)
    if (name.startsWith('@ag-ui/')) assert.equal(entry.version, '1.0.3')
    const metadataUrl = `https://registry.npmjs.org/${name}/${entry.version}`
    const metadataResponse = await fetch(metadataUrl, { signal: AbortSignal.timeout(30000) })
    assert.equal(metadataResponse.status, 200, metadataUrl)
    const metadata = await metadataResponse.json()
    assert.equal(metadata.dist.integrity, entry.integrity, `REGISTRY_INTEGRITY: ${location}`)
    assert.equal(metadata.license, entry.license, `LICENSE: ${location}`)
    const tarball = await fetch(metadata.dist.tarball, { signal: AbortSignal.timeout(30000) })
    assert.equal(tarball.status, 200, metadata.dist.tarball)
    const bytes = Buffer.from(await tarball.arrayBuffer())
    const integrity = `sha512-${createHash('sha512').update(bytes).digest('base64')}`
    assert.equal(integrity, entry.integrity, `TARBALL_INTEGRITY: ${location}`)
    result.push({ location, name, version: entry.version, license: entry.license, integrity,
      bytes: bytes.length, metadataUrl, tarball: metadata.dist.tarball,
      added: !baseline.packages[location], optional: entry.optional === true })
    console.log(`TARBALL_VERIFIED ${name}@${entry.version} ${entry.license}`)
  }
}
await Promise.all(Array.from({ length: 4 }, verifyNext))
result.sort((left, right) => left.location.localeCompare(right.location))
const report = { checkedAt: new Date().toISOString(), lockSha256: createHash('sha256').update(await readFile(path.join(root, 'web/package-lock.json'))).digest('hex'),
  packages: result.length, added: result.filter(entry => entry.added).length, baselineVersionsUnchanged: true, entries: result }
await writeFile(path.join(root, 'evidence/resource-creation/dev-handoff-01/dependency-integrity.json'), `${JSON.stringify(report, null, 2)}\n`)
console.log(`DEPENDENCY_LOCK_PASSED packages=${report.packages} added=${report.added}`)
