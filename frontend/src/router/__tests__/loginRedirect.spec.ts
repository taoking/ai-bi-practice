import { describe, expect, it } from 'vitest'
import { START_LOCATION, createMemoryHistory, createRouter } from 'vue-router'
import { LOGIN_PATH, redirectToLogin } from '../loginRedirect'

function makeRouter() {
  const empty = { render: () => null }
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: empty },
      { path: '/charts/:id', component: empty },
      { path: LOGIN_PATH, component: empty },
    ],
  })
}

async function settle(): Promise<void> {
  await new Promise((resolve) => setTimeout(resolve, 0))
}

describe('redirectToLogin', () => {
  it('goes to /login with the current full path as redirect', async () => {
    const router = makeRouter()
    await router.push('/charts/7?mode=edit#top')

    redirectToLogin(router)
    await settle()

    expect(router.currentRoute.value.path).toBe('/login')
    expect(router.currentRoute.value.query.redirect).toBe('/charts/7?mode=edit#top')
  })

  it('replaces the history entry so Back does not bounce into the expired page', async () => {
    const router = makeRouter()
    await router.push('/')
    await router.push('/charts/1')

    redirectToLogin(router)
    await settle()
    router.back()
    await settle()

    expect(router.currentRoute.value.path).toBe('/')
  })

  it('does nothing before the first navigation has finished (the guard handles that 401)', async () => {
    const router = makeRouter()

    redirectToLogin(router)
    await settle()

    expect(router.currentRoute.value).toBe(START_LOCATION)
    await router.push('/charts/7')
    expect(router.currentRoute.value.fullPath).toBe('/charts/7')
  })

  it('does nothing when already on the login page', async () => {
    const router = makeRouter()
    await router.push('/login?redirect=%2Fcharts%2F1')

    redirectToLogin(router)
    await settle()

    expect(router.currentRoute.value.query.redirect).toBe('/charts/1')
  })
})
