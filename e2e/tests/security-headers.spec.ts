// US-08 安全基线：安全响应头（#36；Nginx 配置 #26，后端 #41）。
import { expect, test, type APIResponse } from '@playwright/test'
import { Api } from '../support/api'

function headerValues(res: APIResponse, name: string): string[] {
  return res
    .headersArray()
    .filter((h) => h.name.toLowerCase() === name.toLowerCase())
    .map((h) => h.value)
}

/** US-08: each required header is present, and every copy (Nginx + backend) has the right value. */
function expectSecurityHeaders(res: APIResponse, where: string): void {
  for (const [name, value] of [
    ['X-Content-Type-Options', 'nosniff'],
    ['X-Frame-Options', 'DENY'],
    ['Referrer-Policy', 'same-origin'],
  ] as const) {
    const got = headerValues(res, name)
    expect(got.length, `${where}: ${name}`).toBeGreaterThan(0)
    for (const v of got) expect(v.toLowerCase(), `${where}: ${name}`).toBe(value.toLowerCase())
  }
  const csps = headerValues(res, 'Content-Security-Policy')
  expect(csps.length, `${where}: Content-Security-Policy`).toBeGreaterThan(0)
  for (const csp of csps) {
    const directives = new Map(
      csp.split(';').map((d) => d.trim()).filter(Boolean).map((d) => {
        const [k, ...v] = d.split(/\s+/)
        return [k.toLowerCase(), v] as const
      }),
    )
    expect(directives.get('frame-ancestors'), `${where}: frame-ancestors in ${csp}`).toEqual(["'none'"])
    // At least default-src 'self' (or stricter 'none'), and no inline / eval scripts.
    expect(["'self'", "'none'"], `${where}: default-src in ${csp}`).toContain(directives.get('default-src')?.[0])
    const script = directives.get('script-src') ?? directives.get('default-src') ?? []
    expect(script, `${where}: script-src in ${csp}`).not.toContain("'unsafe-inline'")
    expect(script, `${where}: script-src in ${csp}`).not.toContain("'unsafe-eval'")
    const objectSrc = directives.get('object-src') ?? directives.get('default-src')
    expect(["'none'"], `${where}: object-src in ${csp}`).toContain(objectSrc?.[0])
  }
}

test.describe('US-08 安全响应头 (#36)', () => {
  test('#36 US-08-2 SPA 页面（index.html）带安全头', async ({ request }) => {
    const res = await request.get('/login')
    expect(res.status()).toBe(200)
    expectSecurityHeaders(res, 'GET /login')
  })

  test('#36 US-08-2 静态资源（/assets/）带安全头', async ({ page, request }) => {
    await page.goto('/login')
    const src = await page.locator('script[src^="/assets/"]').first().getAttribute('src')
    expect(src).toBeTruthy()
    const res = await request.get(src!)
    expect(res.status()).toBe(200)
    expectSecurityHeaders(res, `GET ${src}`)
  })

  test('#36 US-08-2 API 响应（成功与错误）带安全头', async () => {
    const anon = await Api.anonymous()
    expectSecurityHeaders(await anon.get('/api/health'), 'GET /api/health')
    expectSecurityHeaders(await anon.get('/api/auth/me'), 'GET /api/auth/me (401)')
    await anon.dispose()
    const admin = await Api.admin()
    expectSecurityHeaders(await admin.get('/api/users'), 'GET /api/users')
    await admin.dispose()
  })

  test('#36 US-08-2 每个响应只有一个 X-Request-Id（PRD §2.9）', async ({ request }) => {
    for (const path of ['/login', '/api/health', '/api/auth/me']) {
      const res = await request.get(path)
      const ids = headerValues(res, 'X-Request-Id')
      expect(ids, path).toHaveLength(1)
      expect(ids[0], path).toMatch(/^[A-Za-z0-9-]{1,64}$/)
    }
  })

  test('#36 US-08-3 未登录访问 SPA 路由只返回静态页面；浏览器无 CSP 报错', async ({ page }) => {
    const cspErrors: string[] = []
    page.on('console', (m) => {
      if (m.type() === 'error' && /Content Security Policy/i.test(m.text())) cspErrors.push(m.text())
    })
    const apiData: string[] = []
    page.on('response', (r) => {
      if (r.url().includes('/api/') && r.status() === 200 && !r.url().endsWith('/api/health')) apiData.push(r.url())
    })
    await page.goto('/users')
    await expect(page).toHaveURL(/\/login/)
    await expect(page.locator('input[name="username"]')).toBeVisible()
    expect(apiData, 'no API data returned before login').toEqual([])
    expect(cspErrors).toEqual([])
  })
})
