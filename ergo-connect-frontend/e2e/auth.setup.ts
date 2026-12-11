// Signs every persona in through the real login screen (and the role screen for people with two roles), then saves the
// session cookie for the specs. Also records which records exist, so each spec can open someone else's record too.
import fs from 'node:fs'
import { expect, test as setup } from '@playwright/test'
import { IDS_FILE, PASSWORD, PERSONAS, accessToken, authFile, visibleIds } from './support'

for (const p of PERSONAS) {
  setup(`sign in as ${p.key}`, async ({ page }) => {
    await page.goto('/login')
    await page.locator('input[name="email"]').fill(p.email)
    await page.locator('input[name="password"]').fill(PASSWORD)
    const login = page.waitForResponse((r) => r.url().endsWith('/api/auth/login'))
    await page.getByRole('button', { name: 'Sign in' }).click()
    const session = await (await login).json()
    expect(session.otpRequired ?? false, 'dev skips the emailed code').toBe(false)
    if (session.roles.length > 1) {
      await page.waitForURL('**/select-role')
      const name = session.roles.find((r: { code: string }) => r.code === p.role)?.name
      expect(name, `${p.email} holds ${p.role}`).toBeTruthy()
      await page.getByRole('button', { name }).click()
    } else {
      expect(session.activeRole).toBe(p.role)
    }
    await page.waitForURL((u) => u.pathname === '/')
    await expect(page.locator('main')).not.toBeEmpty()
    const now = await (await page.request.post('/api/auth/refresh')).json()
    expect(now.activeRole, 'the session works in the chosen role').toBe(p.role)
    await page.context().storageState({ path: authFile(p.key) })
  })
}

setup('list every record ERGO can see', async ({ browser }) => {
  const all: Record<string, number[]> = {}
  for (const key of ['ergo-admin', 'ergo-management']) {
    const context = await browser.newContext({ storageState: authFile(key) })
    const ids = await visibleIds(context.request, await accessToken(context.request))
    for (const [kind, list] of Object.entries(ids)) all[kind] = [...new Set([...(all[kind] ?? []), ...list])]
    await context.close()
  }
  fs.writeFileSync(IDS_FILE, JSON.stringify(all, null, 1))
  expect(Object.values(all).flat().length, 'the demo data is loaded').toBeGreaterThan(50)
})
