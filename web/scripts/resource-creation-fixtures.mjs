export const catalogId = 'urn:newplatform:a2ui:resource-creation:0.8:1'
export const surfaceId = 'creation-proposal-fixture'
export const input = {
  threadId: 'session-fixture', runId: 'request-fixture', protocolVersion: '1.0', state: {},
  messages: [{ id: 'user-fixture', role: 'user', content: '创建资料整理助手' }], tools: [], context: [],
  forwardedProps: { resourceId: 'model-fixture', attachmentIds: [], creationContext: { resourceType: 'AGENT' },
    protocols: { agUi: '1.0', a2ui: '0.8', catalogId } },
}
export const a2ui = [
  { surfaceUpdate: { surfaceId, components: [
    { id: 'root', component: { Column: { children: { explicitList: ['row', 'name', 'choices', 'shared', 'time', 'files', 'confirm'] } } } },
    { id: 'row', component: { Row: { children: { explicitList: ['notice'] } } } },
    { id: 'notice', component: { Text: { text: { literalString: '仅保存草稿，尚未发布。' } } } },
    { id: 'name', component: { TextField: { label: { literalString: '名称' }, text: { path: '/name' }, textFieldType: 'shortText' } } },
    { id: 'choices', component: { MultipleChoice: { selections: { literalArray: [], path: '/models' }, options: [{ label: { literalString: '合成模型' }, value: 'model-fixture' }], maxAllowedSelections: 1 } } },
    { id: 'shared', component: { CheckBox: { label: { literalString: '确认共享材料' }, value: { path: '/shared' } } } },
    { id: 'time', component: { DateTimeInput: { value: { path: '/at' }, enableDate: true, enableTime: true } } },
    { id: 'files', component: { FileReference: { label: { literalString: '材料' }, fileIds: { literalArray: [], path: '/fileIds' }, purpose: 'KNOWLEDGE_MATERIAL' } } },
    { id: 'confirm', component: { Button: { child: 'confirm-label', action: { name: 'confirm_create', context: [
      { key: 'proposalId', value: { path: '/proposalId' } }, { key: 'revision', value: { path: '/revision' } }, { key: 'hash', value: { path: '/hash' } },
    ] } } } },
    { id: 'confirm-label', component: { Text: { text: { literalString: '确认保存草稿' } } } },
  ] } },
  { dataModelUpdate: { surfaceId, path: '/', contents: [
    { key: 'name', valueString: '资料整理助手' }, { key: 'proposalId', valueString: 'proposal-fixture' },
    { key: 'revision', valueNumber: 1 }, { key: 'hash', valueString: 'fixture-not-authorization' },
    { key: 'shared', valueBoolean: false }, { key: 'at', valueString: '2026-11-04T09:00:00+08:00' },
  ] } },
  { beginRendering: { surfaceId, root: 'root', catalogId } },
]
export const action = { userAction: { name: 'confirm_create', surfaceId, sourceComponentId: 'confirm',
  timestamp: '2026-11-03T10:00:00Z', context: { proposalId: 'proposal-fixture', revision: 1, hash: 'fixture-not-authorization' } } }
export const started = { type: 'RUN_STARTED', protocolVersion: '1.0', threadId: input.threadId, runId: input.runId }
export const finished = { type: 'RUN_FINISHED', threadId: input.threadId, runId: input.runId, outcome: { type: 'success' }, result: { creation: { phase: 'COMPLETED', items: [] } } }
export const waiting = { type: 'CUSTOM', name: 'platform.interaction', value: { interactionId: 'interaction-fixture', phase: 'WAITING_INPUT' } }
export const standardEvents = [
  started,
  { type: 'MESSAGES_SNAPSHOT', messages: input.messages },
  { type: 'STATE_SNAPSHOT', snapshot: { creation: { revision: 1 } } },
  { type: 'STATE_DELTA', delta: [{ op: 'add', path: '/ready', value: true }] },
  { type: 'STEP_STARTED', stepName: 'planning' },
  { type: 'TEXT_MESSAGE_START', messageId: 'reply-fixture', role: 'assistant' },
  { type: 'TEXT_MESSAGE_CONTENT', messageId: 'reply-fixture', delta: '请核对草稿。' },
  { type: 'TEXT_MESSAGE_CONTENT', messageId: 'reply-fixture', delta: '' },
  { type: 'TEXT_MESSAGE_END', messageId: 'reply-fixture' },
  { type: 'TOOL_CALL_START', toolCallId: 'call-fixture', toolCallName: 'lookup_creation_candidates', parentMessageId: 'tool-message-fixture' },
  { type: 'TOOL_CALL_ARGS', toolCallId: 'call-fixture', delta: '{"type":"MODEL"}' },
  { type: 'TOOL_CALL_END', toolCallId: 'call-fixture' },
  { type: 'TOOL_CALL_RESULT', messageId: 'result-fixture', toolCallId: 'call-fixture', content: '{"items":[]}' },
  { type: 'ACTIVITY_SNAPSHOT', messageId: 'activity-fixture', activityType: 'PROGRESS', content: { phase: 'planning' } },
  { type: 'ACTIVITY_DELTA', messageId: 'activity-fixture', activityType: 'PROGRESS', patch: [{ op: 'add', path: '/ready', value: true }] },
  { type: 'REASONING_START', messageId: 'span-fixture' },
  { type: 'REASONING_MESSAGE_START', messageId: 'reasoning-fixture', role: 'reasoning' },
  { type: 'REASONING_MESSAGE_CONTENT', messageId: 'reasoning-fixture', delta: '合成协议测试，非真实推理。' },
  { type: 'REASONING_MESSAGE_END', messageId: 'reasoning-fixture' },
  { type: 'REASONING_END', messageId: 'span-fixture' },
  { type: 'REASONING_ENCRYPTED_VALUE', subtype: 'message', entityId: 'reply-fixture', encryptedValue: 'opaque-fixture' },
  { type: 'SUBAGENT_STARTED', subagentRunId: 'sub-fixture', name: 'synthetic-test' },
  { type: 'SUBAGENT_FINISHED', subagentRunId: 'sub-fixture' },
  { type: 'SUBAGENT_STARTED', subagentRunId: 'sub-error-fixture', name: 'synthetic-error-test' },
  { type: 'SUBAGENT_ERROR', subagentRunId: 'sub-error-fixture', message: '合成失败' },
  { type: 'RAW', event: { synthetic: true } },
  { type: 'CUSTOM', name: 'platform.a2ui.v0_8', value: { messages: a2ui } },
  waiting,
  { type: 'STEP_FINISHED', stepName: 'planning' },
  finished,
]
export const chunkEvents = [
  started,
  { type: 'TEXT_MESSAGE_CHUNK', messageId: 'chunk-fixture', role: 'assistant', delta: '分片文本' },
  { type: 'TOOL_CALL_CHUNK', toolCallId: 'chunk-call', toolCallName: 'lookup_creation_candidates', delta: '{}' },
  { type: 'TOOL_CALL_RESULT', messageId: 'chunk-result', toolCallId: 'chunk-call', content: '{}' },
  { type: 'REASONING_MESSAGE_CHUNK', messageId: 'reasoning-chunk', delta: '合成分片' },
  finished,
]
export const errorEvent = { type: 'RUN_ERROR', code: 'CREATION_MODEL_UNSUPPORTED', message: '合成提供商拒绝工具', metadata: { businessStatus: 'FAILED' } }
export const cancelled = { ...finished, outcome: { type: 'cancelled' }, result: { creation: { phase: 'CANCELLED', items: [] } } }
export const negativeEvents = [
  { type: 'made.up', payload: {} }, { type: 'TEXT_MESSAGE_CONTENT', delta: '缺失 messageId' },
  { ...finished, outcome: 'success' }, { type: 'CUSTOM', name: 'platform.a2ui.v0_8' },
  { ...started, unrecognizedField: true },
]
export const schemaFixtures = [
  ...[...standardEvents, ...chunkEvents, errorEvent, cancelled].map((value, index) => ({ name: `event-${index}-${value.type}`, schema: 'event', valid: true, value })),
  ...negativeEvents.map((value, index) => ({ name: `invalid-event-${index}`, schema: 'event', valid: false, value })),
  { name: 'run-input', schema: 'input', valid: true, value: input },
  { name: 'invalid-run-input', schema: 'input', valid: false, value: { ...input, messages: 'invalid' } },
  ...a2ui.map((value, index) => ({ name: `a2ui-message-${index}`, schema: 'a2ui', valid: true, value })),
  { name: 'a2ui-delete', schema: 'a2ui', valid: true, value: { deleteSurface: { surfaceId } } },
  { name: 'invalid-a2ui', schema: 'a2ui', valid: false, value: { surfaceUpdate: { surfaceId, components: 'invalid' } } },
  { name: 'a2ui-action', schema: 'action', valid: true, value: action },
  { name: 'a2ui-error', schema: 'action', valid: true, value: { error: { code: 'RENDER_FAILED' } } },
  { name: 'invalid-a2ui-action', schema: 'action', valid: false, value: { userAction: { name: 'confirm_create' } } },
  ...a2ui[0].surfaceUpdate.components.map(component => ({ name: `catalog-${component.id}`, schema: 'catalog', valid: true, value: component.component })),
  { name: 'unknown-component', schema: 'catalog', valid: false, value: { Script: { code: 'not-executed' } } },
  { name: 'unknown-action', schema: 'catalog', valid: false, value: { Button: { child: 'label', action: { name: 'publish' } } } },
  { name: 'multiple-components', schema: 'catalog', valid: false, value: { Text: { text: { literalString: 'x' } }, Button: { child: 'x', action: { name: 'confirm_create' } } } },
]
