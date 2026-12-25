import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { runArtifacts, conversationArtifacts } from '../../../web/src/lib/chatHistory.mjs'

const output = process.argv[2]
const events = JSON.parse(readFileSync(resolve(output, 'events.json'), 'utf8'))
const history = JSON.parse(readFileSync(resolve(output, 'history.json'), 'utf8'))
const runId = events[0].runId
let passed = 0, failed = 0
function verify(name, action) {
  try { action(); passed++; console.log(`PASS ${name}`) }
  catch (error) { failed++; console.log(`FAIL ${name} ${error.message}`) }
}
verify('live-real-publication-events-produce-chat-cards', () => {
  const files = runArtifacts([], runId, [], events)
  assert.equal(files.length, 2)
  assert.ok(files.some(file => file.name.endsWith('.pdf')))
  assert.ok(files.some(file => file.name.endsWith('.docx')))
  for (const file of files) assert.equal(file.downloadUrl, `/api/files/${file.id}/download`)
})
verify('real-history-projection-replays-same-artifacts', () => {
  const expected = history[0].artifacts.map(file => file.id).sort()
  assert.deepEqual(runArtifacts(history, runId, events, events).map(file => file.id).sort(), expected)
  assert.deepEqual(conversationArtifacts(history, events, events).map(file => file.id).sort(), expected)
})
verify('publication-events-stay-in-their-run', () => {
  assert.deepEqual(runArtifacts([], 'another-run', events, events), [])
})
verify('history-watermark-allows-only-new-publication', () => {
  const next = { runId, sequence: history[0].artifactSequence + 1, type: 'artifact.ready', payload: { file: { id: 'next-fixture-id', name: 'next.pdf' } } }
  assert.equal(runArtifacts(history, runId, events, [...events, next]).length, 3)
})
verify('empty-authorized-snapshot-does-not-restore-old-events', () => {
  assert.deepEqual(runArtifacts([{ ...history[0], artifacts: [] }], runId, events, events), [])
})
console.log(`ARTIFACT_PROJECTION_RESULT: passed=${passed}, failed=${failed}`)
process.exitCode = failed === 0 && passed === 5 ? 0 : 1
