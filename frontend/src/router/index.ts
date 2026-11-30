import { createRouter, createWebHistory } from 'vue-router'
import { installGuards } from './guards'
import { routes } from './routes'

export const router = createRouter({ history: createWebHistory(), routes })

/** Wire into setHttpHooks in main.ts. */
export const { onUnauthenticated } = installGuards(router)
