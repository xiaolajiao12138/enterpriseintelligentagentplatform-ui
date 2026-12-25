import { createSSRApp, h } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createMemoryHistory, createRouter } from 'vue-router'
import CreationPanel from '../src/components/CreationPanel.vue'
import type { Json } from '../src/lib/types'

export async function renderReturnFixture(run: Json) {
  const router = createRouter({ history: createMemoryHistory(), routes: [{ path: '/:pathMatch(.*)*', component: { render: () => null } }] })
  await router.push('/workbench')
  await router.isReady()
  const app = createSSRApp({ render: () => h(CreationPanel, { run, events: [] }) })
  app.use(router)
  return renderToString(app)
}
