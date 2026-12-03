import { createRouter, createWebHistory } from 'vue-router'
import { installGuards } from './guards'
import { routes } from './routes'

export const router = createRouter({ history: createWebHistory(), routes })

// `npm run dev:fixtures` only (架构 §3.1, #101): the G3 sample page with fixed data, public so it
// works without a backend. vite.config.ts makes the flag the constant 'false' outside that dev
// server, so a build drops this branch with the page and its fixtures (`npm run check:dist`).
if (import.meta.env.VITE_USE_FIXTURES === 'true') {
  router.addRoute({
    path: '/dev/charts',
    name: 'dev-charts',
    component: () => import('../views/dev/ChartSamplesView.vue'),
    meta: { public: true, title: '图表样例' },
  })
}

// installGuards must be the first `beforeEach` on this router: it has to see every navigation
// first (login / role checks, 401 during a pending navigation). Register other guards below.
/** Wire into setHttpHooks in main.ts. */
export const { onUnauthenticated } = installGuards(router)
