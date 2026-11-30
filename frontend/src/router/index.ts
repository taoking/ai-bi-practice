import { createRouter, createWebHistory } from 'vue-router'

// Placeholder route table; #30 replaces it with the real routes and guards.
export const router = createRouter({
  history: createWebHistory(),
  routes: [{ path: '/', component: { render: () => null } }],
})
