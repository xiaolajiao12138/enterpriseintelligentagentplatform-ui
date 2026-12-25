import assert from 'node:assert/strict'
import { readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { resolve } from 'node:path'
import { build } from 'vite'
import vue from '@vitejs/plugin-vue'

const root = fileURLToPath(new URL('../../', import.meta.url))
const evidence = resolve(root, process.env.CREATION_RETURN_EVIDENCE || 'evidence/resource-creation/dev-return-01')
const web = resolve(root, 'web'), outDir = resolve(web, 'node_modules/.cache/resource-creation-return')
await build({ configFile: false, root: web, plugins: [vue()], logLevel: 'warn', build: {
  ssr: resolve(web, 'scripts/creation-return-renderer-fixture.ts'), outDir, emptyOutDir: false, minify: false,
  rollupOptions: { output: { entryFileNames: 'fixture.mjs' } },
} })
const { renderReturnFixture } = await import(pathToFileURL(resolve(outDir, 'fixture.mjs')).href)
const histories = JSON.parse(await readFile(resolve(evidence, 'history-projections.json'), 'utf8'))
let checks = 0
const verify = (condition, label) => { assert.ok(condition, label); checks++; console.log(`PASS ${label}`) }
verify(histories.length === 6, '消费Java生产投影链生成的六种历史夹具')
for (const [index, run] of histories.entries()) {
  const step = run.result.creation.steps[0], processing = step.currentProcessing
  const html = await renderReturnFixture(run)
  await writeFile(resolve(evidence, `return-renderer-${index}.html`), html)
  for (const marker of ['SUCCEEDED', 'fixture-knowledge', 'document-original', 'job-original', '提交时 QUEUED']) {
    verify(html.includes(marker), `${processing.availability}：保留历史 ${marker}`)
  }
  if (processing.availability === 'AVAILABLE') {
    verify(html.includes('INDEXING') && html.includes('RUNNING'), '可见时显示真实当前进度')
  } else {
    verify(html.includes(processing.notice), `${processing.availability}：明确展示当前状态不可用原因`)
    verify(!html.includes('STALE_SUCCEEDED') && !html.includes('STALE_INDEXED'), `${processing.availability}：不显示旧成功投影`)
  }
  if (processing.availability === 'NOT_VISIBLE') verify(!html.includes('href="/knowledge/'), '无VIEW不渲染知识配置链接')
}
console.log(`DEV_RETURN_RENDERER_PASSED checks=${checks} renderer=VUE_SSR input=PRODUCTION_PROJECTION_MEMORY_MAPPERS browser=NOT_EXECUTED`)
