// Shared by the e2e specs: the demo personas, their saved sign-ins, the record kinds and the page checks.
import path from 'node:path'
import { expect, type APIRequestContext, type Browser, type BrowserContext, type Locator, type Page } from '@playwright/test'

/** The dev seed's password for every demo account (DevDataSeeder); never a real account. */
export const PASSWORD = 'ErgoDev#2026'

export interface Persona {
  key: string
  email: string
  role: string
  side: 'ERGO' | 'CUSTOMER' | 'SUPPLIER'
}

/** One signed-in person per active role; the ones holding two roles pick theirs on the role screen. */
export const PERSONAS: Persona[] = [
  { key: 'ergo-admin', email: 'admin@ergo.dev', role: 'ERGO_ADMIN', side: 'ERGO' },
  { key: 'ergo-management', email: 'management@ergo.dev', role: 'ERGO_MANAGEMENT', side: 'ERGO' },
  { key: 'ergo-rfq', email: 'rfq@ergo.dev', role: 'ERGO_RFQ', side: 'ERGO' },
  { key: 'ergo-npd', email: 'npd@ergo.dev', role: 'ERGO_NPD', side: 'ERGO' },
  { key: 'ergo-ofp', email: 'ofp@ergo.dev', role: 'ERGO_OFP', side: 'ERGO' },
  { key: 'ergo-quality', email: 'quality@ergo.dev', role: 'ERGO_QUALITY', side: 'ERGO' },
  { key: 'ergo-kam', email: 'kam@ergo.dev', role: 'ERGO_KAM', side: 'ERGO' },
  { key: 'customer-rfq', email: 'buyer@acme.dev', role: 'CUSTOMER_RFQ', side: 'CUSTOMER' },
  { key: 'customer-npd', email: 'npd@acme.dev', role: 'CUSTOMER_NPD', side: 'CUSTOMER' },
  { key: 'customer-ofp', email: 'logistics@acme.dev', role: 'CUSTOMER_OFP', side: 'CUSTOMER' },
  { key: 'customer-quality', email: 'quality@acme.dev', role: 'CUSTOMER_QUALITY', side: 'CUSTOMER' },
  { key: 'customer-kam', email: 'account@acme.dev', role: 'CUSTOMER_KAM', side: 'CUSTOMER' },
  { key: 'supplier-rfq', email: 'sales@precision.dev', role: 'SUPPLIER_RFQ', side: 'SUPPLIER' },
  { key: 'supplier-npd', email: 'tooling@precision.dev', role: 'SUPPLIER_NPD', side: 'SUPPLIER' },
  { key: 'supplier-ofp', email: 'planner@precision.dev', role: 'SUPPLIER_OFP', side: 'SUPPLIER' },
  { key: 'supplier-quality', email: 'qa@precision.dev', role: 'SUPPLIER_QUALITY', side: 'SUPPLIER' },
  { key: 'supplier-kam', email: 'lead@precision.dev', role: 'SUPPLIER_KAM', side: 'SUPPLIER' },
]

export const persona = (key: string): Persona => PERSONAS.find((p) => p.key === key)!

/** Saved sign-ins hold live session cookies: e2e/.auth is git-ignored. */
export const authFile = (key: string) => path.resolve(import.meta.dirname, '.auth', `${key}.json`)
/** Every record id ERGO Admin and Management can list, written by the setup: "someone else's record" for the rest. */
export const IDS_FILE = path.resolve(import.meta.dirname, '.auth', 'ids.json')

/** Signs in through the real login screen in a new browser context, picking the role on the role screen when the
 *  account holds two. */
export async function signInAs(browser: Browser, email: string, role?: string): Promise<{ page: Page; context: BrowserContext }> {
  const context = await browser.newContext()
  const page = await context.newPage()
  await page.goto('/login')
  await page.locator('input[name="email"]').fill(email)
  await page.locator('input[name="password"]').fill(PASSWORD)
  const login = page.waitForResponse((r) => r.url().endsWith('/api/auth/login'))
  await page.getByRole('button', { name: 'Sign in' }).click()
  const session = await (await login).json()
  expect(session.otpRequired ?? false, 'dev skips the emailed code').toBe(false)
  if (session.roles.length > 1) {
    await page.waitForURL('**/select-role')
    const name = session.roles.find((r: { code: string }) => r.code === role)?.name
    expect(name, `${email} holds ${role}`).toBeTruthy()
    await page.getByRole('button', { name }).click()
  } else if (role) {
    expect(session.activeRole).toBe(role)
  }
  await page.waitForURL((u) => u.pathname === '/')
  return { page, context }
}

export interface RecordKind {
  kind: string
  list: string
  route: (id: number) => string
  api: (id: number) => string
  /** Opened only by ERGO: a customer or supplier sees its own company at /company. */
  ergoOnly?: boolean
}

export const RECORD_KINDS: RecordKind[] = [
  { kind: 'rfq', list: '/api/rfqs?page=0&size=100', route: (id) => `/rfqs/${id}`, api: (id) => `/api/rfqs/${id}` },
  { kind: 'quote', list: '/api/quotes?page=0&size=100', route: (id) => `/quotes/${id}`, api: (id) => `/api/quotes/${id}` },
  { kind: 'npd', list: '/api/npd?page=0&size=100', route: (id) => `/npd/${id}`, api: (id) => `/api/npd/${id}` },
  { kind: 'npd', list: '/api/npd/mine', route: (id) => `/npd/${id}`, api: (id) => `/api/npd/${id}` },
  { kind: 'sample-po', list: '/api/npd/sample-pos?page=0&size=100', route: (id) => `/npd/sample-pos/${id}`, api: (id) => `/api/npd/sample-pos/${id}` },
  { kind: 'production-po', list: '/api/ofp/production-pos?page=0&size=100', route: (id) => `/ofp/production-pos/${id}`, api: (id) => `/api/ofp/production-pos/${id}` },
  { kind: 'order', list: '/api/ofp/orders?page=0&size=100', route: (id) => `/ofp/${id}`, api: (id) => `/api/ofp/orders/${id}` },
  { kind: 'inspection', list: '/api/quality/inspections?page=0&size=100', route: (id) => `/quality/${id}`, api: (id) => `/api/quality/inspections/${id}` },
  { kind: 'ncr', list: '/api/quality/ncrs?page=0&size=100', route: (id) => `/quality/ncrs/${id}`, api: (id) => `/api/quality/ncrs/${id}` },
  { kind: 'deviation', list: '/api/quality/deviations?page=0&size=100', route: (id) => `/quality/deviations/${id}`, api: (id) => `/api/quality/deviations/${id}` },
  { kind: 'document', list: '/api/documents?page=0&size=100', route: (id) => `/documents/${id}`, api: (id) => `/api/documents/${id}` },
  { kind: 'company', list: '/api/companies?page=0&size=100', route: (id) => `/companies/${id}`, api: (id) => `/api/companies/${id}`, ergoOnly: true },
]

export const kindOf = (kind: string) => RECORD_KINDS.find((k) => k.kind === kind)!

/** The screens inside the app shell that take no record id, plus a few addresses nobody should be stuck on. */
export const STATIC_ROUTES = [
  '/', '/rfqs', '/rfqs/new', '/quotes', '/npd/sample-pos', '/ofp/production-pos', '/npd', '/npd/mine', '/ofp', '/ofp/new',
  '/quality', '/quality/new', '/quality/ncrs', '/quality/ncrs/new', '/quality/deviations', '/quality/deviations/new',
  '/communication', '/documents', '/companies', '/suppliers', '/company', '/admin/users', '/admin/permissions',
  '/admin/appearance', '/admin/master-data', '/no-such-page', '/rfqs/abc', '/quality/abc', '/change-password',
]

/** A fresh access token for the saved sign-in (the cookie alone restores the session, as a page load does). */
export async function accessToken(request: APIRequestContext): Promise<string> {
  const res = await request.post('/api/auth/refresh')
  expect(res.ok(), `session refresh answered ${res.status()}`).toBeTruthy()
  return (await res.json()).accessToken as string
}

/** The ids of every record kind this sign-in can list, as the list screens would show them. */
export async function visibleIds(request: APIRequestContext, token: string, side: Persona['side'] = 'ERGO'): Promise<Record<string, number[]>> {
  const out: Record<string, number[]> = {}
  for (const k of RECORD_KINDS) {
    out[k.kind] ??= []
    if (k.ergoOnly && side !== 'ERGO') continue
    const res = await request.get(k.list, { headers: { Authorization: `Bearer ${token}` } })
    if (!res.ok()) continue
    const body = await res.json()
    const items: { id?: unknown }[] = Array.isArray(body) ? body : (body.items ?? [])
    for (const i of items) if (typeof i.id === 'number' && !out[k.kind].includes(i.id)) out[k.kind].push(i.id)
  }
  return out
}

/** Up to n ids evenly spread over the list, first and last included. */
export function spread(ids: number[], n: number): number[] {
  if (ids.length <= n) return [...ids]
  if (n === 1) return [ids[0]]
  return [...new Set(Array.from({ length: n }, (_, i) => ids[Math.round((i * (ids.length - 1)) / (n - 1))]))]
}

export interface ApiCall {
  status: number
  method: string
  path: string
}

/** Console errors, uncaught exceptions and every API answer while a page loads. */
export function watch(page: Page) {
  const errors: string[] = []
  const api: ApiCall[] = []
  page.on('console', (m) => {
    // the browser's own line for an HTTP error answer: the answer itself is checked from `api`
    if (m.type() === 'error' && !m.text().startsWith('Failed to load resource')) errors.push(m.text().slice(0, 400))
  })
  page.on('pageerror', (e) => errors.push(`uncaught: ${e.message.slice(0, 400)}`))
  page.on('response', (r) => {
    const url = new URL(r.url())
    if (url.pathname.startsWith('/api/')) api.push({ status: r.status(), method: r.request().method(), path: url.pathname + url.search })
  })
  return {
    errors,
    api,
    reset() {
      errors.length = 0
      api.length = 0
    },
  }
}

/** Waits for the page's data: network quiet and no spinner or skeleton left. */
export async function settle(page: Page) {
  await page.waitForLoadState('networkidle', { timeout: 15_000 }).catch(() => {})
  await page
    .waitForFunction(() => !document.querySelector('.MuiCircularProgress-indeterminate, .MuiLinearProgress-indeterminate, .MuiSkeleton-root'), null, { timeout: 15_000 })
    .catch(() => {})
  await page.waitForTimeout(150)
}

export interface PageState {
  path: string
  main: string
  bodyLength: number
  denied: boolean
  overflow: number
  shell: boolean
}

export async function inspect(page: Page): Promise<PageState> {
  await settle(page)
  return page.evaluate(() => {
    const main = document.querySelector('main') as HTMLElement | null
    const text = (main?.innerText ?? '').trim()
    return {
      path: location.pathname,
      main: text,
      bodyLength: document.body.innerText.trim().length,
      denied: /access denied/i.test(text),
      overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
      shell: main !== null,
    }
  })
}

/** Every date on screen must read dd/mm/yyyy (24-hour times), whatever the browser's locale. */
export function dateProblems(text: string): string[] {
  const found: string[] = []
  for (const m of text.matchAll(/\b\d{4}-\d{2}-\d{2}\b/g)) found.push(`ISO date "${m[0]}"`)
  for (const m of text.matchAll(/\b(\d{1,2})\/(\d{1,2})\/(\d{2,4})\b/g)) {
    if (Number(m[2]) > 12 || m[3].length !== 4) found.push(`not dd/mm/yyyy "${m[0]}"`)
  }
  for (const m of text.matchAll(/\b(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)[a-z]* \d{1,2},? \d{4}\b/g)) found.push(`month-first date "${m[0]}"`)
  for (const m of text.matchAll(/\b\d{1,2}:\d{2}(?::\d{2})? ?[AP]M\b/gi)) found.push(`12-hour time "${m[0]}"`)
  return found
}

/** Server internals must never reach the screen. */
export const RAW_ERROR = /Failed to convert|java\.|Exception\b|NumberFormat|stack ?trace|org\.springframework|SQLState/i

/** Opens the bell and returns what it lists (the list is fetched when the bell opens: wait for it, then for it on screen). */
export async function bell(page: Page): Promise<string> {
  await settle(page)
  const list = page.waitForResponse((r) => new URL(r.url()).pathname === '/api/notifications' && r.request().method() === 'GET')
  await page.getByRole('button', { name: 'Notifications' }).click()
  const body = await (await list).json()
  const menu = page.getByRole('menu')
  await expect(menu).toBeVisible()
  if (body.items?.length) await expect(menu.getByText(body.items[0].title).first()).toBeVisible()
  const text = (await menu.innerText()).replace(/\s+/g, ' ')
  await page.keyboard.press('Escape')
  await expect(menu).toBeHidden()
  return text
}

/** Locators shared by the walk-through specs (checklist, pilot). */
export const main = (page: Page) => page.locator('main')
export const dialog = (page: Page) => page.getByRole('dialog').last()
export const button = (scope: Page | Locator, name: string | RegExp) => scope.getByRole('button', { name, exact: typeof name === 'string' })
export const esc = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
/** A text field by its label, whether or not it is marked required (MUI adds " *"). */
export const field = (scope: Page | Locator, label: string) => scope.getByLabel(new RegExp(`^${esc(label)}(\\s*\\*)?$`))
/** A MUI select: its accessible name is the label followed by the shown value. */
export const select = (scope: Page | Locator, label: string) => scope.getByRole('combobox', { name: new RegExp(`^${esc(label)}\\b`) })
export async function pick(page: Page, scope: Page | Locator, label: string, option: string | RegExp) {
  await select(scope, label).click()
  await page.getByRole('option', { name: option, exact: typeof option === 'string' }).click()
}
