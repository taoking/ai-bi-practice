// US-04 登录失败限流：经 Nginx 伪造 X-Forwarded-For 无效，计数落在真实 IP 上（#36；后端 #29，Nginx #26）.
// Counters are in memory (US-04 last item): the backend is restarted once before, so the counts
// start from zero whatever the other specs did. Afterwards the host IP stays locked out for
// BI_LOGIN_WINDOW_MINUTES; this is fine because the config runs this file in its own project
// ('rate-limit') that depends on all other tests. With E2E_KEEP=1, restart the backend
// (`bash scripts/env.sh compose restart backend`) before using the kept stack again.
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { ADMIN, compose, LIMITS, uniq } from '../support/env'

async function restartBackend(): Promise<void> {
  compose(['restart', 'backend'])
  const api = await Api.anonymous()
  await expect
    .poll(async () => (await api.get('/api/health')).status(), { timeout: 180_000, intervals: [2_000] })
    .toBe(200)
  await api.dispose()
}

let n = 0
/** A different forged client address on every request. */
function forged(): Record<string, string> {
  n++
  return { 'X-Forwarded-For': `203.0.113.${n % 250}, 198.51.100.${n % 250}`, 'X-Real-IP': `192.0.2.${n % 250}` }
}

test.describe('US-04 登录失败限流 (#36)', () => {
  // The second test continues the IP counter of the first one.
  test.describe.configure({ mode: 'serial', timeout: 600_000 })

  test.beforeAll(async () => {
    test.setTimeout(300_000)
    await restartBackend()
  })

  test('#36 US-04-1/3/4 伪造 X-Forwarded-For 无效：同一（用户名, 真实 IP）失败 5 次后，正确密码也 429', async () => {
    const admin = await Api.admin()
    const victim = await seedUser(admin, 'VIEWER', 'e2e-rl-')
    await admin.dispose()

    const api = await Api.anonymous()
    for (let i = 1; i <= LIMITS.failuresPerUserIp; i++) {
      await expectError(await api.tryLogin(victim.username, `wrong-Passw0rd-${i}`, forged()), 401, 'BAD_CREDENTIALS')
    }
    const blocked = await api.tryLogin(victim.username, victim.password, forged())
    await expectError(blocked, 429, 'LOGIN_RATE_LIMITED')
    expect(Number(blocked.headers()['retry-after'])).toBeGreaterThan(0)
    await api.dispose()
  })

  test('#36 US-04-2/3/5 同一真实 IP 失败 20 次（每次换用户名和伪造 IP）后第 21 次 429，管理员也被拒', async () => {
    // The previous test already spent failuresPerUserIp failures from this IP.
    const api = await Api.anonymous()
    const already = LIMITS.failuresPerUserIp
    for (let i = already + 1; i <= LIMITS.failuresPerIp; i++) {
      // Unknown usernames count the same as known ones (US-04-5).
      await expectError(await api.tryLogin(uniq(`e2e-ghost${i}-`), 'wrong-Passw0rd', forged()), 401, 'BAD_CREDENTIALS')
    }
    const res = await api.tryLogin(uniq('e2e-ghost21-'), 'wrong-Passw0rd', forged())
    await expectError(res, 429, 'LOGIN_RATE_LIMITED')
    expect(Number(res.headers()['retry-after'])).toBeGreaterThan(0)
    await expectError(await api.tryLogin(ADMIN.username, ADMIN.password, forged()), 429, 'LOGIN_RATE_LIMITED')
    await api.dispose()
  })
})
