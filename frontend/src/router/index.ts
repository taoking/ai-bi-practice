import { createRouter, createWebHistory } from 'vue-router'
import { installGuards } from './guards'
import { routes } from './routes'

export const router = createRouter({ history: createWebHistory(), routes })

// installGuards must be the first `beforeEach` on this router: it has to see every navigation
// first (login / role checks, 401 during a pending navigation). Register other guards below.
/** Wire into setHttpHooks in main.ts. */
export const { onUnauthenticated } = installGuards(router)
