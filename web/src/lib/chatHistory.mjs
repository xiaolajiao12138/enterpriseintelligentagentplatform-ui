/** 将当前 SSE 回答放回对应轮次；已存在的助手消息只替换正文，不移动位置或重复追加。 */
export function conversationMessages(history, run, content) {
  if (!run?.id) return history
  const rows = [...history]
  const index = rows.findIndex(message => message.runId === run.id && message.role?.toLowerCase() === 'assistant')
  const answer = { ...(index >= 0 ? rows[index] : {}), id: index >= 0 ? rows[index].id : `run-answer:${run.id}`, runId: run.id, role: 'assistant', content: content || (index >= 0 ? rows[index].content : '') || '', run }
  if (index >= 0) rows[index] = answer
  else {
    const last = rows.findLastIndex(message => message.runId === run.id)
    rows.splice(last >= 0 ? last + 1 : rows.length, 0, answer)
  }
  return rows
}

/** 恢复旧轮时仍观察真正运行/等待中的轮次，排队任务其次，终态只通过历史懒加载轨迹。 */
export function observedSessionRun(messages) {
  const runs = [...new Map(messages.filter(message => message.run?.id).map(message => [message.run.id, message.run])).values()]
  return runs.find(run => ['RUNNING', 'WAITING_INPUT'].includes(run.status)) || runs.find(run => run.status === 'QUEUED')
}

/**
 * 按轮次合并权威历史快照、旧接口轨迹和当前观察成果，三者来源明确分离。
 * @param {readonly Record<string, any>[]} messages
 * @param {string | undefined} runId
 * @param {readonly Record<string, any>[]} replayEvents
 * @param {readonly Record<string, any>[]} liveEvents
 * @returns {Record<string, any>[]}
 */
export function runArtifacts(messages, runId, replayEvents = [], liveEvents = []) {
  if (!runId) return []
  return mergeArtifacts(messages.filter(message => message.runId === runId), replayEvents.filter(event => event.runId === runId), liveEvents.filter(event => event.runId === runId))
}

/**
 * 会话详情汇总已恢复的助手轮次，事件必须属于当前消息中的运行，避免旧会话串入。
 * @param {readonly Record<string, any>[]} messages
 * @param {readonly Record<string, any>[]} replayEvents
 * @param {readonly Record<string, any>[]} liveEvents
 * @returns {Record<string, any>[]}
 */
export function conversationArtifacts(messages, replayEvents = [], liveEvents = []) {
  const runIds = new Set(messages.filter(message => message.role?.toLowerCase() === 'assistant' && message.runId).map(message => message.runId))
  return mergeArtifacts(messages, replayEvents.filter(event => runIds.has(event.runId)), liveEvents.filter(event => runIds.has(event.runId)))
}

function mergeArtifacts(messages, replayEvents, liveEvents) {
  const files = new Map(), snapshots = new Map(), authoritativeRuns = new Set()
  const artifactSequences = new Map()
  const addFile = file => {
    const id = file?.id || file?.fileId
    if (typeof id === 'string' && id) files.set(id, { ...files.get(id), ...file, id })
  }
  for (const message of messages) {
    if (message.role?.toLowerCase() !== 'assistant' || !Array.isArray(message.artifacts)) continue
    // 显式空数组同样代表后端已完成当前权限过滤，不能让旧事件重新补回文件。
    authoritativeRuns.add(message.runId)
    if (Number.isSafeInteger(message.artifactSequence) && message.artifactSequence >= 0) {
      artifactSequences.set(message.runId, Math.max(artifactSequences.get(message.runId) ?? 0, message.artifactSequence))
    }
    for (const file of message.artifacts) {
      const id = file?.id || file?.fileId
      if (typeof id === 'string' && id) { snapshots.set(id, { ...snapshots.get(id), ...file, id }); addFile(file) }
    }
  }
  for (const event of replayEvents) {
    if (event.type !== 'artifact.ready' || authoritativeRuns.has(event.runId)) continue
    addFile(event.payload?.file || event.payload?.artifact || event.payload)
  }
  for (const event of liveEvents) {
    if (event.type !== 'artifact.ready') continue
    // 恢复运行会从 after=0 重放；服务端水位以内及序号未知的引用均不能突破快照。
    const watermark = artifactSequences.get(event.runId)
    if (watermark !== undefined && (!Number.isSafeInteger(event.sequence) || event.sequence <= watermark)) continue
    addFile(event.payload?.file || event.payload?.artifact || event.payload)
  }
  // 实时新 ID 可追加，但重复 ID 的现有名称、类型和大小始终以当前历史快照为准。
  for (const [id, snapshot] of snapshots) files.set(id, { ...files.get(id), ...snapshot })
  return [...files.values()]
}
