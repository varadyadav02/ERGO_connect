// T11 behaviour checks: the session running out (quietly renewed, or ended mid-form), a double click and a stale
// second tab on the same action, empty lists, and paging. Changes data (it raises and reviews RFQs of its own), so it
// runs on the demo seed only.
import { expect, test, type APIRequestContext, type Browser, type Page } from '@playwright/test'
import { accessToken, authFile, persona, settle, signInAs, watch } from './support'

test.describe.configure({ mode: 'serial' })

async function signIn(browser: Browser, key: string): Promise<{ page: Page; request: APIRequestContext }> {
  const p = persona(key)
  const { page, context } = await signInAs(browser, p.email, p.role)
  return { page, request: context.request }
}

/** A fresh RFQ waiting for ERGO's review: the customer clones one of its own and submits it. */
async function submittedRfq(browser: Browser): Promise<{ id: number; number: string }> {
  const context = await browser.newContext({ storageState: authFile('customer-rfq') })
  const auth = { Authorization: `Bearer ${await accessToken(context.request)}` }
  const list = await (await context.request.get('/api/rfqs?page=0&size=100', { headers: auth })).json()
  const source = list.items.find((r: { actions?: string[] }) => r.actions?.includes('CLONE')) ?? list.items[0]
  const clone = await context.request.post(`/api/rfqs/${source.id}/clone`, { headers: auth })
  expect(clone.status(), await clone.text()).toBe(201)
  const draft = await clone.json()
  // a cloned draft has no quote receipt date yet: set one (the same edit the form makes), then submit
  const quoteBy = new Date(Date.now() + 25 * 86_400_000).toISOString().slice(0, 10)
  const edit = await context.request.put(`/api/rfqs/${draft.id}`, {
    headers: auth,
    data: {
      title: draft.title, description: draft.description, specialInstructions: draft.specialInstructions, targetQuoteDate: quoteBy,
      currencyId: draft.currency.id, customerRemarks: draft.customerRemarks,
      items: draft.items.map((i: Record<string, any>) => ({
        partNumber: i.partNumber, revision: i.revision, description: i.description, eau: i.eau, netWeightKg: i.netWeightKg, grossWeightKg: i.grossWeightKg,
        materialId: i.material?.id ?? null, materialSpec: i.materialSpec, coatingId: i.coating?.id ?? null, coatingSpec: i.coatingSpec, remarks: i.remarks, ...i.targets,
      })),
    },
  })
  expect(edit.status(), await edit.text()).toBe(200)
  const submit = await context.request.post(`/api/rfqs/${draft.id}/submit`, { headers: auth, data: { comment: 'e2e: please review' } })
  expect(submit.status(), await submit.text()).toBe(200)
  await context.close()
  return { id: draft.id, number: draft.number }
}

test('an expired access token is renewed without the person noticing', async ({ browser }) => {
  const context = await browser.newContext({ storageState: authFile('customer-rfq') })
  const page = await context.newPage()
  const w = watch(page)
  let refused = 0
  await page.route('**/api/rfqs?**', async (route) => {
    if (refused++ === 0) return route.fulfill({ status: 401, json: { title: 'Unauthorized', status: 401, detail: 'Token expired' } })
    return route.continue()
  })
  await page.goto('/rfqs')
  await settle(page)
  expect(refused, 'the list was asked for again after the renewal').toBeGreaterThan(1)
  expect(w.api.some((c) => c.path === '/api/auth/refresh' && c.status === 200)).toBeTruthy()
  await expect(page.locator('main')).not.toContainText(/error|unauthori[sz]ed|sign in/i)
  expect(page.url()).toContain('/rfqs')
  expect(w.errors).toEqual([])
})

test('a session ended on the server mid-form sends the person to sign in, and nothing is half-saved', async ({ browser }) => {
  const { page, request } = await signIn(browser, 'customer-rfq')
  const w = watch(page)
  const auth = { Authorization: `Bearer ${await accessToken(request)}` }
  const before = (await (await request.get('/api/rfqs?page=0&size=1', { headers: auth })).json()).total
  await page.goto('/rfqs/new')
  await settle(page)
  await page.getByLabel('RFQ Title').fill('e2e: typed before the session ended')
  await page.getByLabel('Part # 1').fill('E2E-SESSION-1') // a draft needs a part number
  expect((await request.post('/api/auth/logout')).status()).toBeLessThan(300) // as if an admin reset the password
  await page.getByRole('button', { name: 'Save as Draft' }).click()
  // either straight to sign-in, or the unsaved-changes question first; never a broken screen
  const leave = page.getByRole('button', { name: 'Leave without saving' })
  await expect(page.locator('input[name="email"]').or(leave)).toBeVisible({ timeout: 15_000 })
  const askedFirst = await leave.isVisible()
  test.info().annotations.push({ type: 'observed', description: askedFirst ? 'the unsaved-changes dialog came first' : 'went straight to sign in' })
  if (askedFirst) await leave.click()
  await page.waitForURL('**/login')
  expect(w.errors).toEqual([])
  // nothing was written by the refused save
  const admin = await browser.newContext({ storageState: authFile('customer-rfq') })
  const after = (await (await admin.request.get('/api/rfqs?page=0&size=1', { headers: { Authorization: `Bearer ${await accessToken(admin.request)}` } })).json()).total
  expect(after).toBe(before)
  await admin.close()
})

test('a double click on Start review starts it once and leaves no error behind', async ({ browser }) => {
  const rfq = await submittedRfq(browser)
  const context = await browser.newContext({ storageState: authFile('ergo-rfq') })
  const page = await context.newPage()
  const w = watch(page)
  await page.goto(`/rfqs/${rfq.id}`)
  await settle(page)
  await page.getByRole('button', { name: 'Start review' }).dblclick()
  await settle(page)
  const posts = w.api.filter((c) => c.method === 'POST' && c.path === `/api/rfqs/${rfq.id}/start-review`)
  test.info().annotations.push({ type: 'observed', description: `start-review answers: ${posts.map((c) => c.status).join(', ')}` })
  expect(posts.filter((c) => c.status < 300)).toHaveLength(1)
  await expect(page.locator('main')).toContainText(/under review/i)
  await expect(page.locator('main .MuiAlert-standardError, main .MuiAlert-colorError')).toHaveCount(0)
  expect(w.errors).toEqual([])
  await context.close()
})

test('a stale second tab gets a clear answer and the current state, not a broken screen', async ({ browser }) => {
  const rfq = await submittedRfq(browser)
  const context = await browser.newContext({ storageState: authFile('ergo-rfq') })
  const first = await context.newPage()
  const second = await context.newPage()
  const w = watch(second)
  for (const page of [first, second]) {
    await page.goto(`/rfqs/${rfq.id}`)
    await settle(page)
  }
  await first.getByRole('button', { name: 'Start review' }).click()
  await settle(first)
  await expect(first.locator('main')).toContainText(/under review/i)
  await second.getByRole('button', { name: 'Start review' }).click()
  await settle(second)
  const answer = w.api.find((c) => c.method === 'POST' && c.path.endsWith('/start-review'))
  expect(answer?.status, 'the server refuses the stale click').toBe(409)
  const alert = second.locator('main [role="alert"]').first()
  await expect(alert).toBeVisible()
  const message = (await alert.innerText()).trim()
  test.info().annotations.push({ type: 'observed', description: `stale tab says: ${message}` })
  expect(message.length).toBeGreaterThan(10)
  expect(message).not.toMatch(/Failed to convert|java\.|Exception|SQL|\b409\b/)
  await expect(second.locator('main'), 'the stale tab shows the record as it is now').toContainText(/under review/i, { timeout: 10_000 })
  expect(w.errors).toEqual([])
  await context.close()
})

test('lists say when a search matches nothing', async ({ browser }) => {
  const context = await browser.newContext({ storageState: authFile('ergo-admin') })
  const page = await context.newPage()
  const problems: string[] = []
  for (const route of ['/rfqs', '/npd', '/npd/sample-pos', '/ofp', '/ofp/production-pos', '/quality', '/quality/ncrs', '/quality/deviations', '/documents', '/companies', '/admin/users']) {
    await page.goto(route)
    await settle(page)
    const search = page.getByLabel(/search/i).first()
    if (!(await search.isVisible().catch(() => false))) {
      // not a defect: these lists have no search (noted in the findings)
      test.info().annotations.push({ type: 'observed', description: `${route}: no search box` })
      continue
    }
    await search.fill('zzqq-matches-nothing')
    await page.waitForTimeout(700) // the lists wait for typing to pause
    await settle(page)
    const rows = await page.locator('main tbody tr').evaluateAll((trs) => trs.filter((tr) => tr.querySelectorAll('td').length > 1).length)
    const text = await page.locator('main').innerText()
    if (rows > 0) problems.push(`${route}: ${rows} rows still shown for a search that matches nothing`)
    if (!/\bno\b[^.\n]*(match|found|yet|result)/i.test(text)) problems.push(`${route}: nothing tells the person the search found nothing`)
  }
  await context.close()
  expect(problems, problems.join('\n')).toEqual([])
})

test('paging shows the right rows and the right totals', async ({ browser }) => {
  const context = await browser.newContext({ storageState: authFile('ergo-admin') })
  const page = await context.newPage()
  const problems: string[] = []
  const label = () => page.locator('main .MuiTablePagination-displayedRows').first().innerText()
  const dataRows = () => page.locator('main tbody tr').evaluateAll((trs) => trs.filter((tr) => tr.querySelectorAll('td').length > 1).length)
  for (const route of ['/rfqs', '/quotes', '/npd', '/npd/sample-pos', '/ofp', '/ofp/production-pos', '/quality', '/quality/ncrs', '/quality/deviations', '/documents']) {
    await page.goto(route)
    await settle(page)
    if (!(await page.locator('main .MuiTablePagination-root').count())) continue
    const m = (await label()).match(/(\d+)\D+(\d+)\D+of\D*(\d+)/)
    if (!m) {
      problems.push(`${route}: paging label "${await label()}"`)
      continue
    }
    const [from, to, total] = m.slice(1).map(Number)
    const rows = await dataRows()
    if (rows !== to - from + 1) problems.push(`${route}: label says ${from}-${to} of ${total} but ${rows} rows are shown`)
  }
  // a list longer than one page: the document library (57 documents in the demo data)
  await page.goto('/documents')
  await settle(page)
  const total = Number((await label()).match(/of\D*(\d+)/)?.[1])
  expect(total, 'the demo data has more documents than one page').toBeGreaterThan(20)
  const size = await dataRows()
  await page.getByRole('button', { name: /next page/i }).click()
  await settle(page)
  const second = (await label()).match(/(\d+)\D+(\d+)/)
  if (Number(second?.[1]) !== size + 1) problems.push(`/documents page 2 starts at ${second?.[1]}, expected ${size + 1}`)
  if ((await dataRows()) !== Math.min(size, total - size)) problems.push(`/documents page 2 shows ${await dataRows()} rows`)
  await context.close()
  expect(problems, problems.join('\n')).toEqual([])
})
