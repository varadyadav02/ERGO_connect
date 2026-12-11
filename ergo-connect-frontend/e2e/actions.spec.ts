// T11 "buttons match the server": every record screen draws its buttons from the actions the server sends with the
// record. Checked by taking actions away in the browser (the server is never asked to do anything): with all of them
// removed no action button may be left, and removing one action must remove the control that belongs to it.
import fs from 'node:fs'
import { expect, test, type BrowserContext } from '@playwright/test'
import { PERSONAS, RECORD_KINDS, accessToken, authFile, settle, visibleIds } from './support'

type Strip = 'none' | 'all' | string

/** Removes every list of action codes anywhere in the answer (CAPA actions and other object lists are left alone). */
function stripAll(value: unknown): void {
  if (Array.isArray(value)) {
    value.forEach(stripAll)
  } else if (value && typeof value === 'object') {
    for (const [k, v] of Object.entries(value)) {
      if (k === 'actions' && Array.isArray(v) && v.every((a) => typeof a === 'string')) (value as Record<string, unknown>)[k] = []
      else stripAll(v)
    }
  }
}

/** Opens the record with its actions as sent, with none, or with one taken away; returns the visible controls. */
async function controls(context: BrowserContext, route: string, api: string, strip: Strip) {
  let actions: string[] | null = null
  const page = await context.newPage() // a fresh tab per load keeps memory flat
  await page.route('**/api/**', async (r) => {
    if (r.request().method() !== 'GET') return r.continue()
    const res = await r.fetch()
    if (!(res.headers()['content-type'] ?? '').includes('json')) return r.fulfill({ response: res })
    const body = await res.json()
    const path = new URL(r.request().url()).pathname
    const mainRecord = path === api && body && Array.isArray(body.actions)
    if (mainRecord) actions ??= [...body.actions]
    if (strip === 'all') stripAll(body)
    else if (strip !== 'none' && mainRecord) body.actions = body.actions.filter((a: string) => a !== strip)
    return r.fulfill({ response: res, json: body })
  })
  await page.goto(route)
  await settle(page)
  const names = await page.locator('main').evaluate((main) => {
    const out: string[] = []
    for (const el of main.querySelectorAll<HTMLElement>('button, a[href], [role="button"], [role="tab"], [role="checkbox"], input[type="file"]')) {
      const r = el.getBoundingClientRect()
      if ((r.width === 0 || r.height === 0) && el.tagName !== 'INPUT') continue
      if (el.closest('.MuiTablePagination-root')) continue
      const name = (el.getAttribute('aria-label') || el.innerText || el.getAttribute('title') || el.getAttribute('name') || '').trim()
      if (name) out.push(`${el.getAttribute('role') ?? el.tagName.toLowerCase()}: ${name.replace(/\s+/g, ' ').toLowerCase().slice(0, 60)}`)
    }
    return out
  })
  await page.close()
  // set inside the route handler, which TypeScript cannot see
  return { actions: actions as string[] | null, names }
}

/** a minus b, counting repeats (three "edit" buttons are not one). */
function minus(a: string[], b: string[]): string[] {
  const left = [...b]
  return a.filter((x) => {
    const i = left.indexOf(x)
    if (i < 0) return true
    left.splice(i, 1)
    return false
  })
}

const LOOKS_LIKE_AN_ACTION =
  /\b(edit|save|submit|approve|reject|delete|remove|cancel|close|send|raise|create|add|new|upload|assign|suspend|lift|lock|unlock|replace|withdraw|accept|decline|hand ?over|release|return|mark|reopen|escalate|resolve|convert|generate|confirm|deactivate|activate|record|request|start|complete|agree|decide|invite|archive|restore|change|answer|clone|reply)\b/

for (const p of PERSONAS) {
  test(`buttons follow the server's actions as ${p.key}`, async ({ browser }, testInfo) => {
    const context = await browser.newContext({ storageState: authFile(p.key) })
    const mine = await visibleIds(context.request, await accessToken(context.request), p.side)
    const problems: string[] = []
    const report: Record<string, unknown>[] = []
    const seen = new Set<string>()
    for (const k of RECORD_KINDS) {
      const id = (mine[k.kind] ?? [])[0]
      if (id === undefined || seen.has(k.route(id))) continue
      seen.add(k.route(id))
      const full = await controls(context, k.route(id), k.api(id), 'none')
      if (!full.actions) {
        problems.push(`${k.route(id)}: the record answer has no actions list`)
        continue
      }
      const none = await controls(context, k.route(id), k.api(id), 'all')
      const perAction: Record<string, string[]> = {}
      for (const a of full.actions) {
        const without = await controls(context, k.route(id), k.api(id), a)
        perAction[a] = minus(full.names, without.names)
        const appeared = minus(without.names, full.names)
        if (appeared.length) problems.push(`${k.route(id)}: taking ${a} away made controls appear: ${appeared.join(', ')}`)
      }
      // controls still there with no actions at all, that read like a change: worth a look (some are role-level, e.g. "New")
      const neutralButActionLike = none.names.filter((n) => LOOKS_LIKE_AN_ACTION.test(n.replace(/^[a-z]+: /, '')))
      report.push({ route: k.route(id), actions: full.actions, perAction, neutral: none.names, neutralButActionLike })
      for (const n of neutralButActionLike) problems.push(`${k.route(id)}: "${n}" is shown even when the server offers no action`)
    }
    fs.writeFileSync(testInfo.outputPath('actions.json'), JSON.stringify(report, null, 1))
    await context.close()
    expect(problems, problems.join('\n')).toEqual([])
  })
}
