// T11 route check: every screen, as every role, opened by address (a deep link) and then refreshed. A screen either
// works or says "Access denied"; it is never blank, never logs an error, never shows a server error or a raw exception,
// and every date reads dd/mm/yyyy. Records are opened twice over: ones the person can list, and ones only ERGO lists.
import fs from 'node:fs'
import { expect, test, type BrowserContext } from '@playwright/test'
import {
  IDS_FILE, PERSONAS, RAW_ERROR, RECORD_KINDS, STATIC_ROUTES, accessToken, authFile, dateProblems, inspect, spread,
  visibleIds, watch, type ApiCall,
} from './support'

interface Target {
  route: string
  expect: 'screen' | 'own' | 'foreign'
  api?: string
}

interface Visit {
  route: string
  how: string
  expect: Target['expect']
  landed: string
  outcome: 'page' | 'denied' | 'blank'
  recordStatus?: number
  calls4xx: string[]
  snippet: string
}

function targetsFor(mine: Record<string, number[]>, all: Record<string, number[]>, ownPerKind: number, foreignPerKind: number) {
  const targets = new Map<string, Target>()
  for (const route of STATIC_ROUTES) targets.set(route, { route, expect: 'screen' })
  for (const k of RECORD_KINDS) {
    for (const id of spread(mine[k.kind] ?? [], ownPerKind)) targets.set(k.route(id), { route: k.route(id), expect: 'own', api: k.api(id) })
    const foreign = (all[k.kind] ?? []).filter((id) => !(mine[k.kind] ?? []).includes(id))
    for (const id of spread(foreign, foreignPerKind)) {
      if (!targets.has(k.route(id))) targets.set(k.route(id), { route: k.route(id), expect: 'foreign', api: k.api(id) })
    }
  }
  const ownRfq = (mine.rfq ?? [])[0]
  if (ownRfq) targets.set(`/rfqs/${ownRfq}/edit`, { route: `/rfqs/${ownRfq}/edit`, expect: 'screen' })
  return [...targets.values()]
}

async function visitAll(context: BrowserContext, targets: Target[], problems: string[], visits: Visit[], label: string, reload = true) {
  for (const t of targets) {
    // a fresh tab per screen: one long-lived tab grows past a gigabyte over a hundred loads
    const page = await context.newPage()
    const w = watch(page)
    for (const how of reload ? ['deep link', 'refresh'] : ['deep link']) {
      w.reset()
      if (how === 'deep link') await page.goto(t.route)
      else await page.reload()
      const s = await inspect(page)
      const at = `${label} ${t.route} (${how})`
      const blank = s.shell ? s.main.length === 0 : s.bodyLength < 20
      const record = t.api ? w.api.filter((c) => c.method === 'GET' && c.path === t.api).at(-1) : undefined
      const calls4xx = w.api.filter((c) => c.status >= 400 && c.status < 500).map((c: ApiCall) => `${c.status} ${c.method} ${c.path}`)
      visits.push({
        route: t.route, how, expect: t.expect, landed: s.path, outcome: blank ? 'blank' : s.denied ? 'denied' : 'page',
        recordStatus: record?.status, calls4xx, snippet: s.main.slice(0, 160).replace(/\s+/g, ' '),
      })
      for (const c of w.api.filter((c) => c.status >= 500)) problems.push(`${at}: server error ${c.status} on ${c.method} ${c.path}`)
      for (const e of w.errors) problems.push(`${at}: console: ${e}`)
      if (blank) problems.push(`${at}: blank screen`)
      if (s.path === '/login') problems.push(`${at}: sent to the login screen (the session was lost)`)
      if (RAW_ERROR.test(s.main)) problems.push(`${at}: raw server error on screen: ${s.main.match(RAW_ERROR)?.[0]}`)
      for (const d of dateProblems(s.main)) problems.push(`${at}: ${d}`)
      if (s.overflow > 1) problems.push(`${at}: page scrolls sideways by ${s.overflow}px at ${page.viewportSize()?.width}px`)
      if (t.expect === 'own' && (s.denied || (record && record.status >= 400))) {
        problems.push(`${at}: a record from this person's own list is refused (${record?.status ?? 'denied'})`)
      }
      if (t.expect === 'own' && !record) problems.push(`${at}: the record was never fetched (expected GET ${t.api})`)
    }
    await page.close()
  }
}

for (const p of PERSONAS) {
  test(`every screen as ${p.key}`, async ({ browser }, testInfo) => {
    const context = await browser.newContext({ storageState: authFile(p.key) })
    const mine = await visibleIds(context.request, await accessToken(context.request), p.side)
    const all = JSON.parse(fs.readFileSync(IDS_FILE, 'utf8')) as Record<string, number[]>
    const problems: string[] = []
    const visits: Visit[] = []
    await visitAll(context, targetsFor(mine, all, 3, 2), problems, visits, p.key)
    fs.writeFileSync(testInfo.outputPath('visits.json'), JSON.stringify(visits, null, 1))
    await context.close()
    expect(problems, problems.join('\n')).toEqual([])
  })
}

for (const key of ['ergo-admin', 'ergo-management', 'customer-rfq', 'supplier-rfq', 'supplier-ofp']) {
  test(`phone width (390 px) as ${key}`, async ({ browser }, testInfo) => {
    const context = await browser.newContext({ storageState: authFile(key), viewport: { width: 390, height: 844 } })
    const mine = await visibleIds(context.request, await accessToken(context.request), PERSONAS.find((x) => x.key === key)!.side)
    const all = JSON.parse(fs.readFileSync(IDS_FILE, 'utf8')) as Record<string, number[]>
    const problems: string[] = []
    const visits: Visit[] = []
    const targets = targetsFor(mine, all, 1, 0)
    await visitAll(context, targets, problems, visits, `${key} @390`, false)
    const page = await context.newPage()
    // a picture of every screen to look over by eye: what fits is a judgement the overflow check cannot make
    for (const t of targets.filter((t) => t.expect !== 'foreign')) {
      await page.goto(t.route)
      await inspect(page)
      await page.screenshot({ path: testInfo.outputPath(`${t.route.replace(/[^a-z0-9]+/gi, '_')}.png`) })
    }
    fs.writeFileSync(testInfo.outputPath('visits.json'), JSON.stringify(visits, null, 1))
    await context.close()
    expect(problems, problems.join('\n')).toEqual([])
  })
}

// DT-015/DT-016: a customer or supplier dashboard shows exactly the sections whose module the role holds (an empty
// section must mean "nothing there", not "not yours"), and the project section counts the OFP projects of an OFP role.
const LEVEL: Record<string, number> = { NV: 0, V: 1, A: 2, O: 3 }
for (const p of PERSONAS.filter((x) => x.side !== 'ERGO')) {
  test(`dashboard sections follow the modules as ${p.key}`, async ({ browser }) => {
    const context = await browser.newContext({ storageState: authFile(p.key) })
    const headers = { Authorization: `Bearer ${await accessToken(context.request)}` }
    const { permissions } = await (await context.request.get('/api/auth/access', { headers })).json()
    const at = (m: string, need: number) => LEVEL[permissions[m] ?? 'NV'] >= need
    const expected = (p.side === 'CUSTOMER'
      ? [['RFQs', at('RFQ', 1)], ['Status of each part', at('QUOTATION', 1)]]
      : [['Assigned RFQs', at('QUOTATION', 2)]]
    ).concat([['NPD projects', at('NPD', 1) || at('OFP', 1)], ['Orders', at('OFP', 1)], ['NCRs', at('QUALITY', 1)]])
      .filter(([, shown]) => shown).map(([title]) => title)
    const page = await context.newPage()
    await page.goto('/')
    await expect(page.locator('main h2').first()).toBeVisible()
    expect(await page.locator('main h2').allInnerTexts()).toEqual(expected)
    if (at('OFP', 1)) {
      const mine = (await (await context.request.get('/api/npd/mine', { headers })).json()) as { stage: string }[]
      const { npdTotal } = await (await context.request.get('/api/dashboard', { headers })).json()
      expect(npdTotal, 'open projects of my own company').toBe(mine.filter((x) => x.stage !== 'CLOSED').length)
    }
    await context.close()
  })
}
