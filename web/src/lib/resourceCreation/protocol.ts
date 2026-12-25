import { EventSchema, RunAgentInputSchema } from '@ag-ui/core/schemas'
import type { BaseEvent } from '@ag-ui/core'

export const creationProtocol = Object.freeze({
  contract: 'resource-creation/1', agUi: '1.0', a2ui: '0.8', catalog: 'creation-catalog/1',
  catalogId: 'urn:newplatform:a2ui:resource-creation:0.8:1',
})
export const creationActions = ['clarify', 'update_proposal', 'confirm_create', 'cancel_proposal'] as const
const eventSchemas = new Map(EventSchema.options.map(schema => [schema.shape.type.value, schema.strict()]))

export function parseCreationEvent(value: unknown): BaseEvent {
  if (!value || typeof value !== 'object' || !('type' in value)) throw new Error('AGUI_EVENT_INVALID')
  const schema = eventSchemas.get(value.type as BaseEvent['type'])
  if (!schema) throw new Error('AGUI_EVENT_UNSUPPORTED')
  const event = schema.parse(value)
  if (event.type === 'RUN_STARTED' && event.protocolVersion !== creationProtocol.agUi) {
    throw new Error('PROTOCOL_UNSUPPORTED')
  }
  return event
}

export function parseCreationInput(value: unknown) {
  const input = RunAgentInputSchema.strict().parse(value)
  if (input.protocolVersion !== creationProtocol.agUi || input.resume !== undefined) throw new Error('PROTOCOL_UNSUPPORTED')
  if (input.tools?.length || input.context?.length) throw new Error('CLIENT_CAPABILITY_INJECTION')
  const props = input.forwardedProps as Record<string, unknown> | undefined
  parseCreationProtocols(props?.protocols)
  return input
}

export function parseCreationProtocols(value: unknown) {
  const protocols = value as Record<string, unknown> | undefined
  if (protocols?.agUi !== creationProtocol.agUi || protocols?.a2ui !== creationProtocol.a2ui || protocols?.catalogId !== creationProtocol.catalogId) {
    throw new Error('PROTOCOL_UNSUPPORTED')
  }
}
