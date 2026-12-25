import { createSSRApp, h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import A2uiSurface from '../src/components/A2uiSurface.vue'
import { applyA2uiMessage } from '../src/lib/resourceCreation/a2ui'
import type { A2uiSurfaceState } from '../src/lib/resourceCreation/a2ui'
import { CreationAgent, creationPlatformEvent } from '../src/lib/resourceCreation/agent'
import type { BaseEvent } from '@ag-ui/core'

export async function renderFixture(messages: unknown[], readOnly = false) {
  const surfaces = new Map<string, A2uiSurfaceState>()
  for (const message of messages) applyA2uiMessage(surfaces, message)
  for (const surface of surfaces.values()) surface.readOnly = readOnly
  return renderToString(createSSRApp({ render: () => h('main', [...surfaces.values()].map(surface => h(A2uiSurface, { surface }))) }))
}
export async function wireFixture(previous: BaseEvent[] = []) {
  const agent = new CreationAgent('fixture-session', '/fixture-not-a-business-api', 'GET', undefined, new AbortController().signal, previous)
  const received: BaseEvent[] = []
  await agent.runAgent({ runId: 'fixture-K0' }, { onEvent: ({ event }) => { received.push(event) } })
  return { messages: agent.messages, state: agent.state, received, platform: received.map(creationPlatformEvent) }
}
