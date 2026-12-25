import { AbstractAgent } from '@ag-ui/client'
import type { BaseEvent, RunAgentInput } from '@ag-ui/core'
import { Observable } from 'rxjs'
import { streamJson } from '../api'
import type { Json, RunEvent } from '../types'
import { parseCreationEvent, parseCreationInput, creationProtocol } from './protocol'

export function creationInput(sessionId: string, requestId: string, modelId: string, content: string, attachmentIds: string[], resourceType?: string) {
  return parseCreationInput({ protocolVersion: '1.0', threadId: sessionId, runId: requestId, state: {},
    messages: [{ id: `user-${requestId}`, role: 'user', content }], tools: [], context: [],
    forwardedProps: { resourceId: modelId, attachmentIds, creationContext: resourceType ? { resourceType } : {},
      protocols: { agUi: creationProtocol.agUi, a2ui: creationProtocol.a2ui, catalogId: creationProtocol.catalogId } } })
}
export class CreationAgent extends AbstractAgent {
  constructor(threadId: string, private path: string, private method: string, private body: unknown, private signal: AbortSignal, private previous: BaseEvent[] = []) {
    super({ threadId, agentId: 'platform-model-chat' })
  }
  get maxProtocolVersion() { return '1.0' }
  run(_input: RunAgentInput): Observable<BaseEvent> {
    return new Observable(observer => {
      const cancellation = new AbortController()
      const abort = () => cancellation.abort()
      this.signal.addEventListener('abort', abort, { once: true })
      if (this.signal.aborted) abort()
      for (const event of this.previous) observer.next(parseCreationEvent(event))
      void streamJson(this.path, this.method, this.body, value => observer.next(parseCreationEvent(value)), cancellation.signal)
        .then(() => observer.complete(), error => observer.error(error))
      return () => { this.signal.removeEventListener('abort', abort); cancellation.abort() }
    })
  }
}
export function creationPlatformEvent(event: BaseEvent): RunEvent {
  const value = event as unknown as Json, metadata = value.metadata || {}
  const base = { eventId: `${metadata.businessRunId}:${metadata.sequence}`, runId: metadata.businessRunId, sessionId: metadata.sessionId,
    sequence: metadata.sequence, timestamp: new Date(value.timestamp || Date.now()).toISOString(), type: metadata.sourceType || 'creation.event', payload: {} as Json }
  if (event.type === 'TEXT_MESSAGE_CONTENT') base.payload = { delta: event.delta, messageId: event.messageId, agentId: metadata.resourceId }
  else if (event.type === 'RUN_STARTED') base.payload = { status: 'QUEUED', executionMode: 'ASSISTED_CREATION', resourceId: metadata.resourceId }
  else if (event.type === 'RUN_FINISHED') base.payload = { status: value.outcome?.type === 'cancelled' ? 'CANCELLED' : 'COMPLETED', result: event.result }
  else if (event.type === 'RUN_ERROR') base.payload = { status: metadata.sourceType === 'run.interrupted' ? 'INTERRUPTED' : 'FAILED', code: event.code, message: event.message, result: metadata.result }
  else if (event.type === 'CUSTOM') base.payload = event.value as Json
  else if (event.type === 'STATE_SNAPSHOT') base.payload = (event.snapshot as Json)?.creation || {}
  else base.payload = { ...value }
  return base as RunEvent
}
