import { createHash } from 'node:crypto'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const repositoryRoot = fileURLToPath(new URL('../../../', import.meta.url))
const destination = path.join(repositoryRoot, 'server/src/main/resources/protocol/resource-creation')
const agUi = { repository: 'ag-ui-protocol/ag-ui', commit: '1a9b3db4ea5145f263c66049e836c8896df66269' }
const a2ui = { repository: 'a2ui-project/a2ui', commit: '9e8a9bac5f08cdb01e4f181d0aa9438ca2e5161b' }
const sources = [
  [agUi, 'spec/1.0/schema.json', 'ag-ui/schema.json', '4b5c93226838a0e72d88e6c5df20633c686c49fcb75d9be2815c6cbf9e48e71a'],
  [agUi, 'sdks/typescript/packages/core/package.json', 'ag-ui/core-package.json', 'a9680f6dcc9274bd128e8ca2e0ca7445f0b107d099e8fd3cd96b2c719349d6b2'],
  [agUi, 'sdks/typescript/packages/client/package.json', 'ag-ui/client-package.json', '5fd6d197f885ef7d88afb66296d516c2aa72bff492e49adc7fa05e64df72c93f'],
  [agUi, 'sdks/typescript/packages/client/src/agent/agent.ts', 'ag-ui/agent.ts', '88c289f334ac620aa69d1319521cb620160d39ceddddfc668da4838968ad3086'],
  [a2ui, 'specification/v0_8/json/server_to_client.json', 'a2ui/server_to_client.json', '03942a4a1bcafb1043e33ccdbf16df94630decb7b467ae4167dd0684481088e7'],
  [a2ui, 'specification/v0_8/json/client_to_server.json', 'a2ui/client_to_server.json', 'c2ae6897203f80bde955ca0dd9fae6ddbf3b985a92b5ebf6f4ad4123364ecb59'],
  [a2ui, 'specification/v0_8/json/standard_catalog_definition.json', 'a2ui/standard_catalog_definition.json', '1639716885e588f9e0d54f4b34304989dd4e6be01e18d8374741f1d2e6a08a2e'],
  [a2ui, 'specification/v0_8/docs/a2ui_protocol.md', 'a2ui/a2ui_protocol.md', '6ddfb3049e3196bc1f13b7f5b2756e1e9e02e663f7aa272ee01b831b87527248'],
  [agUi, 'LICENSE', 'ag-ui/LICENSE'],
  [a2ui, 'LICENSE', 'a2ui/LICENSE'],
]

const verified = []
for (const [origin, sourcePath, localPath, expectedSha256] of sources) {
  const sourceUrl = `https://api.github.com/repos/${origin.repository}/contents/${sourcePath}?ref=${origin.commit}`
  const response = await fetch(sourceUrl, { signal: AbortSignal.timeout(30000) })
  if (!response.ok) throw new Error(`${response.status} ${sourceUrl}`)
  const source = await response.json()
  if (source.encoding !== 'base64') throw new Error(`SOURCE_ENCODING: ${sourcePath}`)
  const bytes = Buffer.from(source.content, 'base64')
  const sha256 = createHash('sha256').update(bytes).digest('hex')
  const gitBlob = createHash('sha1').update(`blob ${bytes.length}\0`).update(bytes).digest('hex')
  if (gitBlob !== source.sha || (expectedSha256 && sha256 !== expectedSha256)) {
    throw new Error(`SOURCE_HASH_MISMATCH: ${sourcePath}`)
  }
  const output = path.join(destination, localPath)
  await mkdir(path.dirname(output), { recursive: true })
  await writeFile(output, bytes)
  verified.push({ ...origin, sourcePath, localPath, sourceUrl, bytes: bytes.length, sha256, gitBlob })
  console.log(`SOURCE_VERIFIED ${localPath} bytes=${bytes.length} sha256=${sha256}`)
}
await writeFile(path.join(destination, 'sources.lock.json'), `${JSON.stringify({
  contract: 'resource-creation/1', agUi: '1.0', a2ui: '0.8', catalog: 'creation-catalog/1', sources: verified,
}, null, 2)}\n`)
const standard = JSON.parse(await readFile(path.join(destination, 'a2ui/standard_catalog_definition.json'), 'utf8'))
const names = ['Column', 'Row', 'Text', 'TextField', 'MultipleChoice', 'CheckBox', 'DateTimeInput', 'Button']
const components = Object.fromEntries(names.map(name => [name, standard.components[name]]))
components.Button.properties.action.properties.name.enum = ['clarify', 'update_proposal', 'confirm_create', 'cancel_proposal']
for (const name of ['Column', 'Row']) {
  components[name].properties.children.required = ['explicitList']
  delete components[name].properties.children.properties.template
}
const textBinding = { type: 'object', additionalProperties: false, properties: { literalString: { type: 'string' }, path: { type: 'string' } }, minProperties: 1 }
components.FileReference = { type: 'object', additionalProperties: false, required: ['label', 'fileIds', 'purpose'], properties: {
  label: textBinding,
  fileIds: { type: 'object', additionalProperties: false, minProperties: 1, properties: { path: { type: 'string' }, literalArray: { type: 'array', items: { type: 'string' } } } },
  purpose: { enum: ['KNOWLEDGE_MATERIAL', 'SKILL_PACKAGE'] },
} }
const localCatalog = { $schema: 'https://json-schema.org/draft/2020-12/schema', $id: 'urn:newplatform:a2ui:resource-creation:0.8:1',
  title: 'creation-catalog/1', oneOf: Object.entries(components).map(([name, definition]) => ({
    type: 'object', additionalProperties: false, required: [name], properties: { [name]: definition },
  })),
}
await writeFile(path.join(destination, 'creation-catalog.schema.json'), `${JSON.stringify(localCatalog, null, 2)}\n`)
console.log('CATALOG_GENERATED creation-catalog/1 components=9')
