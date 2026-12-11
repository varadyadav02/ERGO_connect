// T12: the pilot plan (docs/PILOT_TEST_PLAN.html), RFQ to closure, walked through the screens with every pilot role
// signed in as itself. Changes data. On a fresh demo seed, run it after checklist.spec.ts, which leaves Precision
// suspended and Deccan active again (PILOT_SECOND_SUPPLIER=precision picks Precision as the optional second supplier
// on a seed where Deccan is still suspended).
// Resumable: each finished step is kept in e2e/.auth/pilot-state.json and skipped on the next run. Delete that file
// for a clean walk.
import fs from 'node:fs'
import path from 'node:path'
import { expect, test, type Browser, type Page } from '@playwright/test'
import { RAW_ERROR, accessToken, bell, button, dialog, field, main, pick, select, signInAs } from './support'

test.describe.configure({ mode: 'serial' })

const STATE_FILE = path.resolve(import.meta.dirname, '.auth', 'pilot-state.json')
interface State {
  tag: string
  done: string[]
  rfqId?: number
  rfqNumber?: string
  supplierRef?: string
  quoteId?: number
  samplePoId?: number
  npdId?: number
  productionPoId?: number
  ofpProjectId?: number
  orderId?: number
  ncrId?: number
  samplePoNumber?: string
  npdNumber?: string
  productionPoNumber?: string
  productionRequired?: string
  ofpNumber?: string
  orderNumber?: string
}
const state: State = fs.existsSync(STATE_FILE) ? JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) : { tag: Date.now().toString(36).toUpperCase(), done: [] }
const save = () => fs.writeFileSync(STATE_FILE, JSON.stringify(state, null, 1))

const PART = `PILOT-001-${state.tag}`
const TITLE = `PILOT - brake caliper bracket ${state.tag}`
const TARGET_PRICE = '451.25' // the customer's target price: never shown to a supplier
const SUPPLIER_PRICE = '387.40' // the supplier's piece price: never shown to the customer
const ERGO_PRICE = '436.80' // ERGO's price to the customer

// Section B: who plays each pilot role (demo accounts). Acme is the pilot customer, Shakti the pilot supplier.
const SUPPLIER = { name: 'Shakti Forgings', rfq: 'sales@shakti.dev', npd: 'tooling@shakti.dev', quality1: 'qa@shakti.dev', quality2: 'qa2@shakti.dev', ofp: 'planner@shakti.dev' }
const SECOND =
  process.env.PILOT_SECOND_SUPPLIER === 'precision' ? { name: 'Precision Castings', rfq: 'sales@precision.dev' } : { name: 'Deccan Machining', rfq: 'sales@deccan.dev' }
const WHO: Record<string, [string, string?]> = {
  customerRfq: ['buyer@acme.dev', 'CUSTOMER_RFQ'],
  customerNpd: ['npd@acme.dev'],
  customerQuality: ['quality@acme.dev'],
  customerOfp: ['logistics@acme.dev'],
  supplierRfq: [SUPPLIER.rfq],
  supplierNpd: [SUPPLIER.npd],
  supplierQuality1: [SUPPLIER.quality1],
  supplierQuality2: [SUPPLIER.quality2],
  supplierOfp: [SUPPLIER.ofp],
  secondSupplier: [SECOND.rfq],
  ergoRfq: ['rfq@ergo.dev', 'ERGO_RFQ'],
  ergoKam: ['kam@ergo.dev'],
  ergoNpd: ['npd@ergo.dev', 'ERGO_NPD'],
  ergoQuality: ['quality@ergo.dev'],
  ergoOfp: ['ofp@ergo.dev'],
  management: ['management@ergo.dev'],
  admin: ['admin@ergo.dev'],
}

/** One signed-in tab per pilot role, kept for the whole walk like a person's own browser. */
const tabs = new Map<string, Page>()
async function as(browser: Browser, who: keyof typeof WHO, route?: string): Promise<Page> {
  const [email, role] = WHO[who]
  let page = tabs.get(who)
  if (!page || page.isClosed()) {
    page = (await signInAs(browser, email, role)).page
    tabs.set(who, page)
  }
  if (route) await open(page, route)
  return page
}

async function open(page: Page, route: string) {
  await page.goto(route)
  await settle(page)
}

async function settle(page: Page) {
  await page.waitForLoadState('networkidle', { timeout: 15_000 }).catch(() => {})
  await expect(page.locator('.MuiCircularProgress-indeterminate, .MuiLinearProgress-indeterminate')).toHaveCount(0, { timeout: 15_000 })
}


/** The text a person sees in the page body, for the "must never see" checks. */
async function seen(page: Page): Promise<string> {
  return (await main(page).innerText()).replace(/\s+/g, ' ')
}

async function neverSees(page: Page, what: Record<string, string | RegExp>) {
  const text = await seen(page)
  for (const [label, needle] of Object.entries(what)) {
    const hit = typeof needle === 'string' ? text.includes(needle) : needle.test(text)
    expect(hit, `${page.url()} shows ${label}`).toBe(false)
  }
  expect(text, 'no raw server error').not.toMatch(RAW_ERROR)
}

/** Fills and confirms the comment dialog that every decision opens. */
async function comment(page: Page, text: string, confirm: string | RegExp) {
  const d = dialog(page)
  await expect(d).toBeVisible()
  await d.getByRole('textbox').first().fill(text)
  await button(d, confirm).click()
  await expect(d).toBeHidden()
  await settle(page)
}

/** A required comment: confirming with it empty is refused (button disabled or the dialog stays open with an error). */
async function commentIsRequired(page: Page, confirm: string | RegExp) {
  const d = dialog(page)
  await expect(d).toBeVisible()
  await d.getByRole('textbox').first().fill('')
  const ok = button(d, confirm)
  if (await ok.isEnabled()) {
    await ok.click()
    await expect(d, 'an empty comment is refused').toBeVisible()
  }
}

function inDays(n: number): string {
  const d = new Date(Date.now() + n * 86_400_000)
  return d.toISOString().slice(0, 10)
}

// Section A8: the pilot's test files (not confidential), and one of a wrong type.
const FILES = path.resolve(import.meta.dirname, '.auth', 'pilot-files')
function file(name: string, body: string | Buffer): string {
  fs.mkdirSync(FILES, { recursive: true })
  const at = path.join(FILES, name)
  fs.writeFileSync(at, body)
  return at
}
const PDF = '%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[]/Count 0>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n'
const drawing = () => file(`${PART}-drawing.pdf`, PDF)
const model = () => file(`${PART}-model.step`, 'ISO-10303-21;\nHEADER;\nFILE_DESCRIPTION((\'pilot\'),\'2;1\');\nENDSEC;\nDATA;\nENDSEC;\nEND-ISO-10303-21;\n')
const spec = () => file(`${PART}-spec.pdf`, PDF)
const sheet = () => file(`${PART}-volumes.xlsx`, Buffer.concat([Buffer.from('PK\u0003\u0004'), Buffer.alloc(200, 1)]))
const wrong = () => file(`${PART}-notes.txt`, 'not a drawing')

function step(id: string, title: string, body: (browser: Browser) => Promise<void>) {
  test(`${id} ${title}`, async ({ browser }) => {
    test.skip(state.done.includes(id), 'passed in an earlier run (delete pilot-state.json for a clean walk)')
    await body(browser)
    state.done.push(id)
    save()
  })
}

test.afterAll(async () => {
  for (const page of tabs.values()) await page.context().close()
})

// ---------------------------------------------------------------- Part 1: request for quotation and quotation

step('1.1', 'customer starts a new RFQ', async (browser) => {
  const page = await as(browser, 'customerRfq', '/rfqs')
  await button(page, 'New RFQ').click()
  await page.waitForURL('**/rfqs/new')
  await settle(page)
  await expect(page.getByLabel('RFQ Number')).toHaveValue('Auto-generated')
  await expect(page.getByLabel('RFQ Date')).toHaveValue('Auto-generated')
  await page.getByLabel('RFQ Title').fill(TITLE)
  await page.getByLabel('Expected Quote Receipt Date').fill(inDays(14))
  await page.getByLabel('RFQ Description').fill('Pilot run: bracket for the front brake caliper.')
  await page.getByLabel('Special Instructions').fill('Pilot only. Use the attached drawing revision.')
  await page.getByLabel('Part # 1').fill(PART)
  await page.getByLabel('Revision 1').fill('A')
  await page.getByLabel('Description 1').fill('Brake caliper bracket')
  await page.getByLabel('Annual volume 1').fill('12000')
  await page.getByLabel('Target price 1').fill(TARGET_PRICE)
  await page.getByLabel('Remarks 1').fill('PPAP level 3')
  // every column of the wide part row can be reached by scrolling sideways
  await page.getByLabel('Remarks 1').scrollIntoViewIfNeeded()
  await expect(page.getByLabel('Remarks 1')).toBeInViewport()
  await expect(page.getByLabel('Part # 1'), 'the part number stays in view').toBeInViewport()
})

step('1.2', 'customer attaches the four files; a wrong type is refused', async (browser) => {
  const page = await as(browser, 'customerRfq')
  await page.getByLabel('Attach 2D Drawing').setInputFiles(drawing())
  await page.getByLabel('Attach 3D Models').setInputFiles(model())
  await page.getByLabel('Attach Specifications').setInputFiles(spec())
  await page.getByLabel('Attach Additional Data File').setInputFiles(sheet())
  for (const name of ['drawing.pdf', 'model.step', 'spec.pdf', 'volumes.xlsx']) await expect(main(page).getByText(`${PART}-${name}`)).toBeVisible()
  await page.getByLabel('Attach 2D Drawing').setInputFiles(wrong())
  await expect(main(page).getByText(/notes\.txt: 2D Drawing accepts PDF, IGS, IGES, DOC, DOCX only/)).toBeVisible()
  await expect(main(page).getByText(`${PART}-notes.txt`, { exact: true }), 'the refused file is not listed').toHaveCount(0)
})

step('1.3', 'customer adds and deletes a row; Cancel warns and Stay keeps everything', async (browser) => {
  const page = await as(browser, 'customerRfq')
  await button(page, '+ Add Another Part').click()
  await expect(page.getByLabel('Part # 2')).toBeVisible()
  await button(page, 'Delete part 2').click()
  await expect(page.getByLabel('Part # 2')).toHaveCount(0)
  await page.getByLabel('Remarks 1').fill('PPAP level 3, first article report')
  await button(page, 'Cancel').click()
  await expect(dialog(page).getByText('Leave without saving?')).toBeVisible()
  await button(dialog(page), 'Stay on this page').click()
  await expect(page).toHaveURL(/\/rfqs\/new$/)
  await expect(page.getByLabel('RFQ Title')).toHaveValue(TITLE)
  await expect(page.getByLabel('Remarks 1')).toHaveValue('PPAP level 3, first article report')
  await expect(main(page).getByText(`${PART}-drawing.pdf`)).toBeVisible()
})

step('1.4', 'customer saves a draft, reopens it and submits', async (browser) => {
  const page = await as(browser, 'customerRfq')
  await button(page, 'Save as Draft').click()
  await page.waitForURL(/\/rfqs\/\d+$/, { timeout: 60_000 })
  await settle(page)
  state.rfqId = Number(page.url().split('/').pop())
  save()
  await expect(main(page)).toContainText('Draft')
  await button(page, 'Edit').click()
  await page.waitForURL(`**/rfqs/${state.rfqId}/edit`)
  await settle(page)
  await expect(page.getByLabel('RFQ Title')).toHaveValue(TITLE)
  await expect(page.getByLabel('Part # 1')).toHaveValue(PART)
  await expect(page.getByLabel('Target price 1')).toHaveValue(TARGET_PRICE.replace(/0+$/, '').replace(/\.$/, ''))
  for (const name of ['drawing.pdf', 'model.step', 'spec.pdf', 'volumes.xlsx']) await expect(main(page).getByText(`${PART}-${name}`), `the draft kept ${name}`).toBeVisible()
  await button(page, 'Preview and submit →').click()
  await button(dialog(page), 'Confirm and submit').click()
  const done = page.getByRole('dialog', { name: 'RFQ submitted' })
  await expect(done).toBeVisible({ timeout: 60_000 })
  const number = (await done.innerText()).match(/RFQ number: (\S+)/)?.[1]
  expect(number, 'customer prefix, year and serial').toMatch(new RegExp(`^AA-${new Date().getFullYear()}-\\d{3,}$`))
  state.rfqNumber = number
  save()
  await button(done, 'View RFQ').click()
  await page.waitForURL(`**/rfqs/${state.rfqId}`)
  await settle(page)
  await expect(main(page)).toContainText('Submitted')
  await expect(button(main(page), 'Edit'), 'a submitted RFQ can no longer be edited').toHaveCount(0)
})

step('1.5', 'ERGO starts the review and asks the customer a question', async (browser) => {
  const page = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  await expect(main(page)).toContainText('Acme Automotive')
  await button(page, 'Start review').click()
  await settle(page)
  await expect(main(page)).toContainText('Under Review')
  await page.getByRole('tab', { name: 'Parts & suppliers' }).click()
  await settle(page)
  await page.getByRole('tab', { name: 'Documents' }).click()
  await settle(page)
  for (const name of ['drawing.pdf', 'model.step', 'spec.pdf', 'volumes.xlsx']) await expect(main(page).getByText(`${PART}-${name}`).first(), `ERGO sees ${name}`).toBeVisible()
  await page.getByRole('tab', { name: 'Overview' }).click()
  await settle(page)
  await expect(main(page), 'ERGO sees the target price').toContainText(/451[.,]25/)
  await button(page, 'Ask customer').click()
  await commentIsRequired(page, 'Send question')
  await comment(page, 'Pilot question: is the drawing revision A final, and is 12000 pieces per year firm?', 'Send question')
  await expect(main(page)).toContainText(/Clarification/i)
})

step('1.6', 'customer reads the question, edits and answers', async (browser) => {
  const page = await as(browser, 'customerRfq', '/')
  expect(await bell(page), 'the bell shows the question').toContain(state.rfqNumber!)
  await open(page, `/rfqs/${state.rfqId}`)
  await expect(main(page)).toContainText('is the drawing revision A final')
  await expect(main(page)).toContainText(/Clarification|Under Review/i)
  await button(page, 'Edit').click()
  await page.waitForURL(`**/rfqs/${state.rfqId}/edit`)
  await settle(page)
  await page.getByLabel('Remarks 1').fill('PPAP level 3; drawing revision A is final')
  await button(page, 'Preview and answer →').click()
  await button(dialog(page), 'Confirm and answer').click()
  await page.waitForURL(`**/rfqs/${state.rfqId}`, { timeout: 60_000 })
  await settle(page)
  await button(page, 'Answer and resubmit').click()
  await commentIsRequired(page, 'Submit')
  await comment(page, 'Revision A is final and 12000 pieces per year is firm.', 'Submit')
  const ergo = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  await expect(main(ergo), 'the answer reaches ERGO').toContainText('Revision A is final and 12000 pieces per year is firm.')
})

step('1.7', 'ERGO sends the part to the pilot supplier and the second supplier', async (browser) => {
  const page = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  if (await button(page, 'Start review').count()) {
    await button(page, 'Start review').click()
    await settle(page)
  }
  await page.getByRole('tab', { name: 'Parts & suppliers' }).click()
  await settle(page)
  await page.getByRole('checkbox', { name: `Select ${PART} to send` }).check()
  await button(page, 'Send 1 selected part to suppliers').click()
  const d = dialog(page)
  const pick = d.getByRole('combobox', { name: 'Suppliers (choose one or several)' })
  for (const supplier of [SUPPLIER.name, SECOND.name]) {
    await pick.fill(supplier.split(' ')[0])
    await page.getByRole('option', { name: new RegExp(`^${supplier}`) }).click()
  }
  await d.getByLabel('Quotes due by').fill(inDays(10))
  for (const name of ['drawing.pdf', 'model.step', 'spec.pdf', 'volumes.xlsx']) await expect(d.getByRole('checkbox', { name: new RegExp(`${PART}-${name.replace('.', '\\.')}$`) })).toBeChecked()
  await button(d, 'Send').click()
  await expect(d).toBeHidden({ timeout: 30_000 })
  await settle(page)
  await expect(main(page)).toContainText('Sent to suppliers')
})

step('1.8', 'the supplier opens the request, downloads the files and submits a quote', async (browser) => {
  const page = await as(browser, 'supplierRfq', '/')
  await bell(page)
  await open(page, '/quotes')
  const row = main(page).getByRole('row').filter({ hasText: PART })
  await expect(row).toHaveCount(1)
  state.supplierRef = (await row.innerText()).match(/RFQ-\d{4}-\d{5}/)?.[0]
  expect(state.supplierRef, 'a neutral reference like RFQ-2026-xxxxx').toBeTruthy()
  await row.click()
  await page.waitForURL(/\/quotes\/\d+$/)
  await settle(page)
  state.quoteId = Number(page.url().split('/').pop())
  save()
  const leaks = { 'the customer name': 'Acme', 'the customer RFQ number': state.rfqNumber!, 'the target price': /451[.,]25/ }
  await neverSees(page, leaks)
  await page.getByRole('tab', { name: 'Part details' }).click()
  await settle(page)
  await neverSees(page, leaks)
  await page.getByRole('tab', { name: 'Files' }).click()
  await settle(page)
  await neverSees(page, leaks)
  const download = page.waitForEvent('download')
  await main(page).getByText(`${PART}-drawing.pdf`).first().click()
  expect((await download).suggestedFilename()).toBe(`${PART}-drawing.pdf`)
  await page.getByRole('tab', { name: /your quote/i }).click()
  await settle(page)
  await fillQuote(page, { price: SUPPLIER_PRICE, profit: '32' })
  await button(page, 'Preview and submit').click()
  await expect(dialog(page)).toContainText('Preview your quote before submitting')
  await button(dialog(page), 'Confirm and submit').click()
  await expect(dialog(page)).toBeHidden({ timeout: 30_000 })
  await settle(page)
  await expect(main(page)).toContainText('Submitted')
})

/** The supplier's quote: price, its five-part breakdown (summing to the price), MOQ, validity and lead times. */
async function fillQuote(page: Page, q: { price: string; profit: string }) {
  await page.getByLabel('Valid until').fill(inDays(90))
  const currency = page.getByRole('combobox', { name: 'Currency' })
  if (!/INR/.test((await currency.innerText()) ?? '')) {
    await currency.click()
    await page.getByRole('option', { name: /^INR/ }).click()
  }
  await page.getByLabel('MOQ (pieces)').fill('500')
  await page.getByLabel('Production piece price').fill(q.price)
  const rest = (Number(q.price) - Number(q.profit) - 210 - 38 - 12).toFixed(2)
  await page.getByLabel('Raw material').fill('210')
  await page.getByLabel('Processing').fill(rest)
  await page.getByLabel('Overhead').fill('38')
  await page.getByLabel('Packaging').fill('12')
  await page.getByLabel('Profit').fill(q.profit)
  await page.getByLabel('Production from PO (days)').fill('45')
  await page.getByLabel('Samples (days)').fill('30')
}

step('1.9', 'ERGO asks the supplier for a revision', async (browser) => {
  const page = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  await page.getByRole('tab', { name: 'Supplier quotations' }).click()
  await settle(page)
  await button(page, `Actions for ${SUPPLIER.name}`).click()
  await page.getByRole('menuitem', { name: 'Revision required' }).click()
  await commentIsRequired(page, 'Send back')
  await comment(page, 'Pilot: please review the processing cost, it is above our benchmark.', 'Send back')
  await expect(main(page)).toContainText(/Revision required/i)
})

step('1.10', 'the supplier reads the comment, revises and resubmits', async (browser) => {
  const page = await as(browser, 'supplierRfq', `/quotes/${state.quoteId}`)
  await expect(main(page)).toContainText('please review the processing cost')
  await fillQuote(page, { price: SUPPLIER_PRICE, profit: '28' })
  await button(page, 'Preview and resubmit as version 2').click()
  await button(dialog(page), 'Resubmit as version 2').click()
  await expect(dialog(page)).toBeHidden({ timeout: 30_000 })
  await settle(page)
  const ergo = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  await ergo.getByRole('tab', { name: 'Supplier quotations' }).click()
  await settle(ergo)
  await expect(main(ergo).getByRole('row').filter({ hasText: SUPPLIER.name }), 'the revised quote reaches ERGO').toContainText('Resubmitted')
})

step('1.11', 'ERGO selects the quote and sends its own quotation to the customer', async (browser) => {
  const page = await as(browser, 'ergoRfq', `/rfqs/${state.rfqId}`)
  await page.getByRole('tab', { name: 'Supplier quotations' }).click()
  await settle(page)
  await button(page, `Actions for ${SUPPLIER.name}`).click()
  await page.getByRole('menuitem', { name: 'Select for customer' }).click()
  await settle(page)
  await expect(main(page).getByText('Selected', { exact: true })).toBeVisible()
  await button(page, `Actions for ${SUPPLIER.name}`).click()
  await page.getByRole('menuitem', { name: 'Send to customer' }).click()
  const d = dialog(page)
  await expect(d).toContainText('Generate quotation for the customer')
  await d.getByLabel(`Production piece price for ${PART}`).fill(ERGO_PRICE)
  await d.getByLabel('Valid until').fill(inDays(60))
  await button(d, 'Generate and send to customer').click()
  await expect(d).toBeHidden({ timeout: 30_000 })
  await settle(page)
  const customer = await as(browser, 'customerRfq', '/')
  expect(await bell(customer), 'the customer is told the quotation is ready').toMatch(new RegExp(`${state.rfqNumber}[^]*quotation`, 'i'))
})

step('1.12', 'the customer puts the quotation on hold, then approves it', async (browser) => {
  const page = await as(browser, 'customerRfq', `/rfqs/${state.rfqId}`)
  await expect(main(page)).toContainText(/Quotation Submitted/i)
  await button(page, 'Open quotation').click()
  await settle(page)
  const leaks = { 'the supplier': SUPPLIER.name, "the supplier's price": /387[.,]40?\b/, "the second supplier": SECOND.name }
  await expect(main(page), "ERGO's price").toContainText(/436[.,]80/)
  await neverSees(page, leaks)
  await button(page, 'Put on hold').click()
  await commentIsRequired(page, 'Put on hold')
  await comment(page, 'Pilot: waiting for our budget approval.', 'Put on hold')
  await expect(main(page)).toContainText(/on hold/i)
  await button(page, 'Approve').click()
  await commentIsRequired(page, 'Approve')
  await comment(page, 'Pilot: budget approved, go ahead with samples.', 'Approve')
  await expect(main(page)).toContainText(/Approved/i)
  await neverSees(page, leaks)
})

step('1.13', 'the second supplier sees only its own request', async (browser) => {
  const page = await as(browser, 'secondSupplier', '/quotes')
  const row = main(page).getByRole('row').filter({ hasText: PART })
  await expect(row).toHaveCount(1)
  await neverSees(page, { 'the first supplier': SUPPLIER.name, "the first supplier's price": /387[.,]40?\b/, 'the customer': 'Acme', 'the target price': /451[.,]25/ })
  await row.click()
  await page.waitForURL(/\/quotes\/\d+$/)
  await settle(page)
  expect(Number(page.url().split('/').pop())).not.toBe(state.quoteId)
  await neverSees(page, { 'the first supplier': SUPPLIER.name, "the first supplier's price": /387[.,]40?\b/, 'the customer': 'Acme', 'the target price': /451[.,]25/ })
})

// ---------------------------------------------------------------- shared by parts 2 and 3

const ERGO_NPD_NAME = 'Kavya Reddy' // npd@ergo.dev
const ERGO_QUALITY_NAME = 'Kiran Kumar' // quality@ergo.dev
const ERGO_OFP_NAME = 'Vikram Singh' // ofp@ergo.dev

/** Waits for the answer to a write the next action makes, and returns its JSON. */
async function answerTo<T>(page: Page, method: string, pathname: string, act: () => Promise<void>): Promise<T> {
  const answer = page.waitForResponse((r) => r.request().method() === method && new URL(r.url()).pathname === pathname)
  await act()
  const res = await answer
  expect(res.ok(), `${method} ${pathname} answered ${res.status()}`).toBe(true)
  return (await res.json()) as T
}

async function tab(page: Page, name: string) {
  await main(page).getByRole('tab', { name, exact: true }).click()
  await settle(page)
}

/** The chip next to the record's heading: a project's stage, an order's status. */
const headerChip = (page: Page) => main(page).locator('h1').locator('xpath=following-sibling::*[1]')
const progressText = async (page: Page) => (await main(page).getByText(/\d+ of \d+ activities done/).innerText()).trim()
const validationChip = (page: Page) => main(page).getByText('Quality validation and final approval', { exact: true }).locator('xpath=following-sibling::*[1]')

/** ERGO adds a step the supplier owns, in a given stage, with no planned date (the supplier plans it). */
async function addSupplierStep(page: Page, name: string, stage: string) {
  await tab(page, 'Activities')
  await button(main(page), 'Add activity').click()
  const d = dialog(page)
  await expect(d.getByRole('heading', { name: 'Add activity' })).toBeVisible()
  await field(d, 'Activity name').fill(name)
  await field(d, 'Description').fill(`Pilot step: ${name.toLowerCase()}.`)
  await pick(page, d, 'Stage', stage)
  await pick(page, d, 'Assign to', SUPPLIER.name)
  await d.getByLabel('Mandatory').check()
  await button(d, 'Add').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(main(page).getByRole('row').filter({ hasText: name })).toContainText(SUPPLIER.name)
}

/** ERGO hands the plan to the supplier. */
async function assignPlan(page: Page) {
  await tab(page, 'Overview')
  await button(main(page), 'Assign plan to supplier').click()
  await button(dialog(page), 'Assign plan').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
}

/** The supplier gives every one of its steps a planned date. */
async function planEveryStep(page: Page) {
  await tab(page, 'Activities')
  const rows = main(page).getByRole('row').filter({ has: page.getByRole('button', { name: 'Plan', exact: true }) })
  const n = await rows.count()
  expect(n, 'the supplier has steps to plan').toBeGreaterThan(0)
  for (let i = 0; i < n; i++) {
    await button(rows.nth(i), 'Plan').click()
    const d = dialog(page)
    await field(d, 'Planned date').fill(inDays(20 + i * 7))
    await button(d, 'Save').click()
    await expect(d).toBeHidden()
    await settle(page)
  }
}

/** A plan action from the Overview tab: Submit plan, Agree plan. */
async function planAction(page: Page, action: 'Submit plan' | 'Agree plan') {
  await tab(page, 'Overview')
  await button(main(page), action).click()
  await button(dialog(page), action).click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
}

/** The step's owner reports it done. */
async function stepDone(page: Page, name: string) {
  await tab(page, 'Activities')
  const row = main(page).getByRole('row').filter({ hasText: name })
  await button(row, 'Update progress').click()
  const d = dialog(page)
  await expect(d.getByRole('heading', { name: `Update progress: ${name}` })).toBeVisible()
  await pick(page, d, 'Status', 'Done')
  await field(d, 'Remarks').fill(`Pilot: ${name.toLowerCase()} done.`)
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(row).toContainText('Done')
}

/** ERGO closes the current stage; the header then shows the next one. */
async function closeStage(page: Page, next: string) {
  await tab(page, 'Overview')
  await button(main(page), 'Close stage').click()
  await button(dialog(page), 'Close stage').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  await expect(headerChip(page)).toHaveText(next)
}

/** Closing is refused while a mandatory step of the stage is open; nothing changes. */
async function closeStageRefused(page: Page, because: RegExp) {
  await tab(page, 'Overview')
  const before = await headerChip(page).innerText()
  await button(main(page), 'Close stage').click()
  await button(dialog(page), 'Close stage').click()
  await expect(dialog(page).getByRole('alert')).toContainText(because)
  await button(dialog(page), 'Cancel').click()
  await expect(headerChip(page)).toHaveText(before)
}

/** ERGO Quality inspects (creates and submits); Management, who did not inspect, passes or rejects it. */
async function inspect(browser: Browser, kind: 'NPD' | 'OFP (order)', recordId: number, batch: string, result: 'Pass' | 'Reject'): Promise<number> {
  const quality = await as(browser, 'ergoQuality', '/quality')
  await main(quality).getByRole('link', { name: 'New inspection', exact: true }).click() // a link styled as a button
  await quality.waitForURL('**/quality/new')
  await settle(quality)
  await pick(quality, main(quality), 'Inspection of', kind)
  await field(main(quality), 'Linked record id').fill(String(recordId))
  await field(main(quality), 'Part number').fill(PART)
  await field(main(quality), 'Batch / lot no.').fill(batch)
  await main(quality).getByLabel('Visible to the customer').check()
  await button(main(quality), 'Create inspection').click()
  await quality.waitForURL(/\/quality\/\d+$/)
  await settle(quality)
  const id = Number(quality.url().split('/').pop())
  await expect(main(quality)).toContainText(`${kind} #${recordId}`)
  await button(main(quality), 'Submit').click()
  const d = dialog(quality)
  await field(d, 'Quantity checked').fill('25')
  await field(d, 'Quantity rejected').fill(result === 'Pass' ? '0' : '4')
  await field(d, 'Inspection date').fill(inDays(0))
  await field(d, 'Remarks').fill(`Pilot ${batch}: ${result === 'Pass' ? 'all characteristics within tolerance' : 'bore diameter out of tolerance'}.`)
  await button(d, 'Submit').click()
  await expect(d).toBeHidden()
  await settle(quality)
  await expect(button(main(quality), result), 'the inspector cannot decide its own inspection').toHaveCount(0)
  const management = await as(browser, 'management', `/quality/${id}`)
  await button(main(management), result).click()
  if (result === 'Reject') await commentIsRequired(management, 'Reject')
  await comment(management, result === 'Pass' ? 'Pilot: verified against the drawing.' : 'Pilot: bore out of tolerance, lot cannot be accepted.', result)
  await expect(main(management)).toContainText(result === 'Pass' ? 'Passed' : 'Rejected')
  return id
}

/** Supplier Quality submits; the submitter cannot validate its own round; ERGO Quality and a second Supplier Quality approve. */
async function validate(browser: Browser, projectId: number) {
  const qa1 = await as(browser, 'supplierQuality1', `/npd/${projectId}`)
  if (await button(main(qa1), 'Approve internally and submit').count()) {
    await button(main(qa1), 'Approve internally and submit').click()
    await button(dialog(qa1), 'Submit to validation').click()
    await expect(dialog(qa1)).toBeHidden()
    await settle(qa1)
  }
  await expect(validationChip(qa1)).toHaveText('In quality validation')
  await expect(button(main(qa1), 'Approve'), 'the submitter cannot validate its own round').toHaveCount(0)
  const own = await qa1.request.post(`/api/npd/${projectId}/validation/decide`, {
    headers: { Authorization: `Bearer ${await accessToken(qa1.request)}` },
    data: { approved: true, comment: 'Pilot: own approval', returnStage: null },
  })
  expect(own.status(), 'the server refuses it too').toBe(409)
  expect(await own.text()).toMatch(/colleague/)
  for (const who of ['ergoQuality', 'supplierQuality2'] as const) {
    const page = await as(browser, who, `/npd/${projectId}`)
    await button(main(page), 'Approve').click()
    await comment(page, `Pilot: validated by ${who === 'ergoQuality' ? 'ERGO Quality' : 'a second supplier quality engineer'}.`, 'Approve')
  }
  const ergo = await as(browser, 'ergoQuality', `/npd/${projectId}`)
  await expect(validationChip(ergo)).toHaveText('Quality validated')
}

/** Customer NPD and Customer Quality both approve; only the second approval completes it. */
async function customerApproves(browser: Browser, projectId: number) {
  const npd = await as(browser, 'customerNpd', `/npd/${projectId}`)
  await neverSees(npd, { 'the supplier': SUPPLIER.name, "the supplier's price": /387[.,]40?\b/ })
  await button(main(npd), 'Approve').click()
  await comment(npd, 'Pilot: fitment trial passed on our line.', 'Approve')
  await expect(validationChip(npd), 'one approval is not enough').toHaveText('In customer review')
  const quality = await as(browser, 'customerQuality', `/npd/${projectId}`)
  await neverSees(quality, { 'the supplier': SUPPLIER.name })
  await button(main(quality), 'Approve').click()
  await comment(quality, 'Pilot: quality records accepted.', 'Approve')
  await expect(validationChip(quality)).toHaveText('Customer approved')
}

// ---------------------------------------------------------------- Part 2: Sample PO and sample project

const STEP_MATERIAL = 'Raw material availability'
const STEP_TOOLING = 'Tooling readiness'
const STEP_TRIAL = 'Trial run and sample inspection'

step('2.1', 'the customer raises a Sample PO for the approved part; the KAM is told', async (browser) => {
  const page = await as(browser, 'customerNpd', '/npd/sample-pos')
  const row = main(page).getByRole('row').filter({ hasText: PART })
  await expect(row.first(), 'the part is listed under approved parts without a Sample PO').toBeVisible()
  await button(row.first(), 'Raise Sample PO').click()
  const d = dialog(page)
  await expect(d.getByRole('heading', { name: `Sample PO for ${PART}` })).toBeVisible()
  await field(d, 'Your PO number').fill(`PILOT-SPO-${state.tag}`)
  await field(d, 'Sample quantity').fill('25')
  await field(d, 'Required by').fill(inDays(45))
  await field(d, 'Remarks').fill('Pilot sample lot for fitment trials.')
  const po = await answerTo<{ id: number; samplePoNumber: string }>(page, 'POST', '/api/npd/sample-pos', () => button(d, 'Submit Sample PO').click())
  state.samplePoId = po.id
  state.samplePoNumber = po.samplePoNumber
  save()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(main(page).getByRole('row').filter({ hasText: po.samplePoNumber })).toContainText('Submitted to KAM')
  const kam = await as(browser, 'ergoKam', '/')
  expect(await bell(kam), 'the KAM is told').toMatch(new RegExp(`${po.samplePoNumber}|${PART}`))
})

step('2.2', 'the KAM returns the Sample PO with a comment', async (browser) => {
  const page = await as(browser, 'ergoKam', `/npd/sample-pos/${state.samplePoId}`)
  await button(main(page), 'Return to customer').click()
  await commentIsRequired(page, 'Return Sample PO')
  await comment(page, 'Pilot: please raise the quantity to 30 pieces, 5 are for our own lab.', 'Return Sample PO')
  await expect(main(page)).toContainText('Returned for correction')
  const customer = await as(browser, 'customerNpd', `/npd/sample-pos/${state.samplePoId}`)
  await expect(main(customer), 'the customer reads the comment').toContainText('Returned for correction: Pilot: please raise the quantity to 30 pieces')
})

step('2.3', 'the customer corrects and resubmits; the KAM is told again', async (browser) => {
  const page = await as(browser, 'customerNpd', `/npd/sample-pos/${state.samplePoId}`)
  await button(main(page), 'Correct & resubmit').click()
  const d = dialog(page)
  await field(d, 'Sample quantity').fill('30')
  await button(d, 'Resubmit Sample PO').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(main(page)).toContainText('Submitted to KAM')
  await expect(main(page)).toContainText('30 pcs')
  const kam = await as(browser, 'ergoKam', '/')
  expect(await bell(kam)).toMatch(new RegExp(`${state.samplePoNumber}|${PART}`))
})

step('2.4', 'the KAM creates the sample project; the supplier cannot see it yet', async (browser) => {
  const page = await as(browser, 'ergoKam', `/npd/sample-pos/${state.samplePoId}`)
  await button(main(page), 'Create project').click()
  const d = dialog(page)
  await pick(page, d, 'ERGO NPD', ERGO_NPD_NAME)
  await pick(page, d, 'ERGO Quality', ERGO_QUALITY_NAME)
  await field(d, 'Comment (optional)').fill('Pilot: please plan with Shakti Forgings.')
  await button(d, 'Create project').click()
  await page.waitForURL(/\/npd\/\d+$/)
  await settle(page)
  state.npdId = Number(page.url().split('/').pop())
  state.npdNumber = (await main(page).locator('h1').innerText()).trim()
  save()
  await expect(headerChip(page)).toHaveText('Planning')
  const supplier = await as(browser, 'supplierNpd', '/npd/mine')
  await expect(main(supplier).getByText(PART), 'not on the supplier list before the plan is assigned').toHaveCount(0)
  await open(supplier, `/npd/${state.npdId}`)
  await expect(main(supplier).getByRole('heading', { name: state.npdNumber })).toHaveCount(0)
})

step('2.5', 'ERGO NPD builds the plan and assigns it; now the supplier sees the project', async (browser) => {
  const page = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  await addSupplierStep(page, STEP_MATERIAL, 'Planning')
  await addSupplierStep(page, STEP_TOOLING, 'Tooling & Material Release')
  await addSupplierStep(page, STEP_TRIAL, 'Trial Execution')
  await assignPlan(page)
  await expect(main(page)).toContainText('Assigned to supplier')
  const supplier = await as(browser, 'supplierNpd', '/')
  expect(await bell(supplier), 'the supplier is told').toContain(state.npdNumber!)
  await open(supplier, '/npd/mine')
  await expect(main(supplier).getByRole('row').filter({ hasText: PART })).toHaveCount(1)
  await open(supplier, `/npd/${state.npdId}`)
  await neverSees(supplier, { 'the customer': 'Acme', 'the customer RFQ number': state.rfqNumber!, 'the target price': /451[.,]25/ })
})

step('2.6', 'the supplier cannot submit an undated plan; dates every step and submits', async (browser) => {
  const page = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await button(main(page), 'Submit plan').click()
  await button(dialog(page), 'Submit plan').click()
  await expect(dialog(page).getByRole('alert'), 'refused while a step has no date').toContainText('Give every step a planned date before submitting')
  await button(dialog(page), 'Cancel').click()
  await planEveryStep(page)
  await planAction(page, 'Submit plan')
  await expect(main(page)).toContainText('With ERGO for agreement')
  await tab(page, 'Activities')
  await expect(button(main(page), 'Update progress'), 'no work on the steps before the plan is agreed').toHaveCount(0)
})

step('2.7', 'ERGO NPD sends the plan back; the supplier resubmits; ERGO agrees', async (browser) => {
  const page = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  await button(main(page), 'Send back').click()
  await commentIsRequired(page, 'Send back')
  await comment(page, 'Pilot: tooling readiness must be at least a week earlier.', 'Send back')
  const supplier = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await expect(main(supplier), 'the comment reaches the supplier').toContainText('ERGO asked for changes: Pilot: tooling readiness must be at least a week earlier.')
  await tab(supplier, 'Activities')
  await button(main(supplier).getByRole('row').filter({ hasText: STEP_TOOLING }), 'Plan').click()
  await field(dialog(supplier), 'Planned date').fill(inDays(18))
  await button(dialog(supplier), 'Save').click()
  await expect(dialog(supplier)).toBeHidden()
  await planAction(supplier, 'Submit plan')
  await open(page, `/npd/${state.npdId}`)
  await planAction(page, 'Agree plan')
  await expect(main(page)).toContainText('The plan is agreed. Execution is under way.')
  await open(supplier, `/npd/${state.npdId}`)
  await tab(supplier, 'Activities')
  await expect(button(main(supplier), 'Update progress').first(), 'work starts once the plan is agreed').toBeVisible()
})

step('2.8', 'the steps are worked and the stages closed up to Final Sample Readiness', async (browser) => {
  const ergo = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  const before = await progressText(ergo)
  await closeStageRefused(ergo, /Complete these mandatory activities before closing this stage: Raw material availability/)
  const supplier = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await stepDone(supplier, STEP_MATERIAL)
  await open(ergo, `/npd/${state.npdId}`)
  expect(await progressText(ergo), 'the progress figure rises').not.toBe(before)
  await closeStage(ergo, 'Commercial & Sourcing Readiness')
  await closeStage(ergo, 'Tooling & Material Release')
  await closeStageRefused(ergo, /Tooling readiness/)
  await open(supplier, `/npd/${state.npdId}`)
  await stepDone(supplier, STEP_TOOLING)
  await open(ergo, `/npd/${state.npdId}`)
  await closeStage(ergo, 'Trial Preparation')
  await closeStage(ergo, 'Trial Execution')
  await open(supplier, `/npd/${state.npdId}`)
  await stepDone(supplier, STEP_TRIAL)
  await open(ergo, `/npd/${state.npdId}`)
  await closeStage(ergo, 'Final Sample Readiness')
  await tab(ergo, 'Stage History')
  for (const stage of ['Planning', 'Commercial & Sourcing Readiness', 'Tooling & Material Release', 'Trial Preparation', 'Trial Execution']) {
    await expect(main(ergo), `the stage history shows ${stage}`).toContainText(stage)
  }
})

step('2.9', 'ERGO Quality inspects the sample; an approver who did not inspect passes it', async (browser) => {
  await inspect(browser, 'NPD', state.npdId!, 'SAMPLE-01', 'Pass')
})

step('2.10', 'Supplier Quality approves internally and submits; ERGO Quality is told', async (browser) => {
  const page = await as(browser, 'supplierQuality1', `/npd/${state.npdId}`)
  await button(main(page), 'Approve internally and submit').click()
  await button(dialog(page), 'Submit to validation').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  await expect(validationChip(page)).toHaveText('In quality validation')
  const quality = await as(browser, 'ergoQuality', '/')
  expect(await bell(quality), 'ERGO Quality is told').toContain(state.npdNumber!)
})

step('2.11', 'ERGO Quality rejects with a reason; the project goes back for rework', async (browser) => {
  const page = await as(browser, 'ergoQuality', `/npd/${state.npdId}`)
  await button(main(page), 'Reject').click()
  const d = dialog(page)
  await expect(button(d, 'Reject'), 'a reason and a stage are required').toBeDisabled()
  await pick(page, d, 'Send back to', 'Trial Execution')
  await expect(button(d, 'Reject')).toBeDisabled()
  await field(d, 'Reason').fill('Pilot: surface finish on the mounting face is out of specification.')
  await button(d, 'Reject').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(headerChip(page)).toHaveText('Trial Execution')
  const supplier = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await expect(main(supplier), 'the supplier reads the reason').toContainText('surface finish on the mounting face')
  await tab(supplier, 'Activities')
  await expect(main(supplier).getByRole('row').filter({ hasText: STEP_TRIAL }), 'the finished step is reopened').not.toContainText('Done')
})

step('2.12', 'the supplier redoes the step, the stage closes again and a new round is submitted', async (browser) => {
  const supplier = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await stepDone(supplier, STEP_TRIAL)
  const ergo = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  await closeStage(ergo, 'Final Sample Readiness')
  const qa1 = await as(browser, 'supplierQuality1', `/npd/${state.npdId}`)
  await button(main(qa1), 'Approve internally and submit').click()
  await button(dialog(qa1), 'Submit to validation').click()
  await expect(dialog(qa1)).toBeHidden()
  await settle(qa1)
  await expect(main(qa1)).toContainText('Round 2')
})

step('2.13', 'the submitter is refused; ERGO Quality and a second Supplier Quality validate', async (browser) => {
  await validate(browser, state.npdId!)
})

step('2.14', 'ERGO NPD closes Final Sample Readiness; the customer is asked to review', async (browser) => {
  const page = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  await closeStage(page, 'Customer Feedback')
  await expect(validationChip(page)).toHaveText('In customer review')
  const customer = await as(browser, 'customerNpd', '/')
  expect(await bell(customer), 'the customer is asked to review').toContain(state.npdNumber!)
})

step('2.15', 'Customer NPD and Customer Quality both approve; the customer never sees the supplier', async (browser) => {
  await customerApproves(browser, state.npdId!)
  const page = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  await closeStage(page, 'Approved for Production Handover')
})

// ---------------------------------------------------------------- Part 3: production PO, production project, order and delivery

const STEP_CAPACITY = 'Production capacity confirmation'

step('3.1', 'the customer releases the production PO; the KAM is told', async (browser) => {
  const page = await as(browser, 'customerOfp', '/ofp/production-pos')
  const row = main(page).getByRole('row').filter({ hasText: PART })
  await expect(row.first(), 'the approved sample is listed').toBeVisible()
  await button(row.first(), 'Release production PO').click()
  const d = dialog(page)
  await expect(d.getByRole('heading', { name: `Production PO for ${PART}` })).toBeVisible()
  state.productionRequired = inDays(75)
  await field(d, 'Your PO number').fill(`PILOT-PPO-${state.tag}`)
  await field(d, 'Production quantity').fill('6000')
  await field(d, 'Required by').fill(state.productionRequired)
  const po = await answerTo<{ id: number; productionPoNumber: string }>(page, 'POST', '/api/ofp/production-pos', () => button(d, 'Submit production PO').click())
  state.productionPoId = po.id
  state.productionPoNumber = po.productionPoNumber
  save()
  await expect(d).toBeHidden()
  const kam = await as(browser, 'ergoKam', '/')
  expect(await bell(kam), 'the KAM is told').toMatch(new RegExp(`${po.productionPoNumber}|${PART}`))
})

step('3.2', 'the KAM creates the OFP project', async (browser) => {
  const page = await as(browser, 'ergoKam', `/ofp/production-pos/${state.productionPoId}`)
  await button(main(page), 'Create OFP project').click()
  const d = dialog(page)
  await pick(page, d, 'ERGO OFP', ERGO_OFP_NAME)
  await pick(page, d, 'ERGO Quality', ERGO_QUALITY_NAME)
  await button(d, 'Create project').click()
  await page.waitForURL(/\/npd\/\d+$/)
  await settle(page)
  state.ofpProjectId = Number(page.url().split('/').pop())
  state.ofpNumber = (await main(page).locator('h1').innerText()).trim()
  save()
  await expect(main(page).getByText('OFP project', { exact: true })).toBeVisible()
})

step('3.3', 'the production project runs like the sample one, skipping tooling and trial preparation', async (browser) => {
  const id = state.ofpProjectId!
  const ergo = await as(browser, 'ergoOfp', `/npd/${id}`)
  await addSupplierStep(ergo, STEP_CAPACITY, 'Planning')
  await assignPlan(ergo)
  const supplier = await as(browser, 'supplierOfp', `/npd/${id}`)
  await planEveryStep(supplier)
  await planAction(supplier, 'Submit plan')
  await open(ergo, `/npd/${id}`)
  await planAction(ergo, 'Agree plan')
  await open(supplier, `/npd/${id}`)
  await stepDone(supplier, STEP_CAPACITY)
  await open(ergo, `/npd/${id}`)
  await closeStage(ergo, 'Commercial & Sourcing Readiness')
  await closeStage(ergo, 'Trial Execution') // Tooling & Material Release and Trial Preparation are skipped
  await closeStage(ergo, 'Final Sample Readiness')
  await inspect(browser, 'NPD', id, 'PROD-FA-01', 'Pass')
  await validate(browser, id)
  await open(ergo, `/npd/${id}`)
  await closeStage(ergo, 'Customer Feedback')
  await customerApproves(browser, id)
  await open(ergo, `/npd/${id}`)
  await closeStage(ergo, 'Approved for Production Handover')
  await tab(ergo, 'Stage History')
  for (const skipped of ['Tooling & Material Release', 'Trial Preparation']) await expect(main(ergo), `${skipped} is skipped`).not.toContainText(skipped)
})

step('3.4', 'Handover to OFP creates the order with the production PO details', async (browser) => {
  const page = await as(browser, 'ergoOfp', `/npd/${state.ofpProjectId}`)
  if (!state.orderId) {
    await button(main(page), 'Handover to OFP').click()
    const d = dialog(page)
    await field(d, 'Ordered quantity').fill('6000')
    // left empty on purpose: the customer PO number and the date come from the production PO
    await button(d, 'Create order').click()
    await page.waitForURL(/\/ofp\/\d+$/)
    state.orderId = Number(page.url().split('/').pop())
    save()
  } else await open(page, `/ofp/${state.orderId}`) // a rerun: the handover is done and cannot be repeated
  // the URL changes before the order page renders: wait for its heading, not the project's
  await expect(main(page).locator('h1')).toHaveText(/^ORD-/)
  await settle(page)
  state.orderNumber = (await main(page).locator('h1').innerText()).trim()
  save()
  const text = await main(page).innerText()
  expect(text).toContain(`PILOT-PPO-${state.tag}`)
  expect(text).toMatch(/6,?000/)
  const [y, m, dd] = state.productionRequired!.split('-')
  expect(text, 'the required date of the production PO').toContain(`${dd}/${m}/${y}`)
  await expect(headerChip(page)).toHaveText('Order Created')
})

/** A workflow action on the order, from its header, confirmed in the dialog; the header chip then shows the new status. */
async function orderAction(page: Page, action: string, next: string) {
  await button(main(page), action).click()
  await button(dialog(page), action).click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  await expect(headerChip(page)).toHaveText(next)
}

step('3.5', 'the order is advanced step by step, with material and production details', async (browser) => {
  const page = await as(browser, 'ergoOfp', `/ofp/${state.orderId}`)
  for (const next of ['Material Ordered', 'Material Received', 'Production Started', 'In Inspection', 'Packaging in Progress']) await orderAction(page, 'Advance status', next)
  await expect(button(main(page), 'Advance status'), 'the walk ends at packaging').toHaveCount(0)
  await tab(page, 'Material')
  await button(main(page), 'Add material status').click()
  let d = dialog(page)
  await pick(page, d, 'Material status', 'Received')
  await pick(page, d, 'Inspection', 'Passed')
  await field(d, 'Ordered on').fill(inDays(-20))
  await field(d, 'Expected receipt').fill(inDays(-6))
  await field(d, 'Actual receipt').fill(inDays(-5))
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  const supplier = await as(browser, 'supplierOfp', `/ofp/${state.orderId}`)
  await neverSees(supplier, { 'the customer': 'Acme', 'the customer PO': `PILOT-PPO-${state.tag}` })
  await tab(supplier, 'Production')
  await button(main(supplier), 'Add production step').click()
  d = dialog(supplier)
  await field(d, 'Process step').fill('Forging and machining')
  await field(d, 'Planned qty').fill('6000')
  await field(d, 'Completed qty').fill('6000')
  await field(d, 'Accepted qty').fill('5988')
  await field(d, 'Rejected qty').fill('12')
  await pick(supplier, d, 'Status', 'Done')
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await open(page, `/ofp/${state.orderId}`)
  await tab(page, 'Audit trail')
  for (const change of [/Material Ordered|MATERIAL_ORDERED/, /Packaging in Progress|PACKAGING_IN_PROGRESS/]) await expect(main(page), 'the history shows each change').toContainText(change)
})

step('3.6', 'dispatch is blocked until an inspection has passed', async (browser) => {
  const page = await as(browser, 'ergoOfp', `/ofp/${state.orderId}`)
  await expect(button(main(page), 'Mark dispatch ready'), 'not offered before an inspection has passed').toHaveCount(0)
  const res = await page.request.post(`/api/ofp/orders/${state.orderId}/dispatch-ready`, {
    headers: { Authorization: `Bearer ${await accessToken(page.request)}` },
    data: { comment: null },
  })
  // an unmet rule, not a clash with another change: 422 with the rule in words
  expect(res.status(), 'the server refuses it too').toBe(422)
  expect(await res.text()).toContain('inspections must pass')
})

step('3.7', 'a failed inspection raises an NCR, worked through CAPA to closure', async (browser) => {
  await inspect(browser, 'OFP (order)', state.orderId!, `LOT-${state.tag}-1`, 'Reject')
  const page = await as(browser, 'ergoQuality', '/quality/ncrs')
  await main(page).getByRole('link', { name: 'New NCR', exact: true }).click() // a link styled as a button
  await page.waitForURL('**/quality/ncrs/new')
  await settle(page)
  await pick(page, main(page), 'Linked module', 'OFP (order)')
  await field(main(page), 'Linked record id').fill(String(state.orderId))
  await field(main(page), 'Issue category').fill('Dimensional')
  await field(main(page), 'Target closure date').fill(inDays(14))
  await field(main(page), 'Issue description').fill('Pilot: bore diameter out of tolerance on 4 of 25 pieces.')
  await button(main(page), 'Create NCR').click()
  await page.waitForURL(/\/quality\/ncrs\/\d+$/)
  await settle(page)
  state.ncrId = Number(page.url().split('/').pop())
  save()
  await expect(main(page), 'linked to the order').toContainText(`OFP (order) #${state.orderId}`)
  const move = async (action: string, fill: [string, string][]) => {
    await button(main(page), action).click()
    const d = dialog(page)
    for (const [label, value] of fill) await field(d, label).fill(value)
    await button(d, action).click()
    await expect(d).toBeHidden()
    await settle(page)
  }
  await move('Move to containment', [['Containment action', 'Pilot: lot quarantined, 100% sorting of the remaining stock.']])
  await move('Move to root cause', [['Root cause', 'Pilot: worn boring tool insert, not changed at the set interval.']])
  await move('Move to CAPA', [])
  await button(main(page), 'Add CAPA action').click()
  const d = dialog(page)
  await pick(page, d, 'Type', 'Corrective')
  await field(d, 'Action description').fill('Pilot: change the insert every 400 pieces and log it.')
  await field(d, 'Target date').fill(inDays(7))
  await button(d, 'Add action').click()
  await expect(d).toBeHidden()
  await settle(page)
  const capa = main(page).getByRole('row').filter({ hasText: 'change the insert every 400 pieces' })
  await capa.locator('input[type="file"]').setInputFiles(file(`${PART}-capa-evidence.pdf`, PDF))
  await expect(capa).toContainText(`${PART}-capa-evidence.pdf`)
  await button(capa, 'Close').click()
  await settle(page)
  await move('Submit for closure', [
    ['Corrective action', 'Pilot: insert change interval set to 400 pieces.'],
    ['Preventive action', 'Pilot: tool life added to the control plan for all boring operations.'],
  ])
  await expect(button(main(page), 'Close'), 'whoever filed the NCR cannot close it').toHaveCount(0)
  const management = await as(browser, 'management', `/quality/ncrs/${state.ncrId}`)
  await button(main(management), 'Close').click()
  await comment(management, 'Pilot: CAPA verified effective.', 'Close')
  await expect(headerChip(management)).toHaveText('Closed')
})

step('3.8', 'a new inspection passes; dispatch is now allowed', async (browser) => {
  await inspect(browser, 'OFP (order)', state.orderId!, `LOT-${state.tag}-2`, 'Pass')
  const page = await as(browser, 'ergoOfp', `/ofp/${state.orderId}`)
  await expect(button(main(page), 'Mark dispatch ready')).toBeVisible()
})

step('3.9', 'dispatch, transit, and delivery only with a proof of delivery on file', async (browser) => {
  const page = await as(browser, 'ergoOfp', `/ofp/${state.orderId}`)
  // continues from the order's current status, so a rerun after a failure does not repeat a move
  const status = async () => (await headerChip(page).innerText()).trim()
  if ((await status()) === 'Packaging in Progress') await orderAction(page, 'Mark dispatch ready', 'Dispatch Ready')
  if ((await status()) === 'Dispatch Ready') await orderAction(page, 'Dispatch', 'Dispatched')
  if ((await status()) === 'Dispatched') {
    await tab(page, 'Shipments')
    await button(main(page), 'Add shipment').click()
    const add = dialog(page)
    await select(add, 'Shipment mode').click()
    await page.getByRole('option').nth(1).click()
    await field(add, 'Transporter').fill('Pilot Roadways')
    await field(add, 'Tracking number').fill(`PILOT-TRK-${state.tag}`)
    await field(add, 'ETA').fill(inDays(4))
    await button(add, 'Save').click()
    await expect(add).toBeHidden()
    await settle(page)
    await orderAction(page, 'Mark in transit', 'In Transit')
  }
  await expect(headerChip(page)).toHaveText('In Transit')
  // without a proof of delivery the button is not offered, and the server refuses a direct call
  await expect(button(main(page), 'Mark delivered'), 'not offered without a proof of delivery').toHaveCount(0)
  const early = await page.request.post(`/api/ofp/orders/${state.orderId}/delivered`, {
    headers: { Authorization: `Bearer ${await accessToken(page.request)}` },
    data: { comment: null },
  })
  expect(early.status(), 'the server refuses it too').toBe(422)
  expect(await early.text()).toContain('proof-of-delivery')
  await tab(page, 'Shipments')
  await button(main(page).getByRole('row').filter({ hasText: 'Pilot Roadways' }), 'Edit').click()
  const d = dialog(page)
  await field(d, 'Actual delivery date').fill(inDays(0))
  await d.locator('input[type="file"]').setInputFiles(file(`${PART}-pod.pdf`, PDF))
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  await orderAction(page, 'Mark delivered', 'Delivered')
})

step('3.10', 'the customer follows the order and its shipment, never the supplier', async (browser) => {
  const page = await as(browser, 'customerOfp', `/ofp/${state.orderId}`)
  await expect(headerChip(page)).toHaveText('Delivered')
  await neverSees(page, { 'the supplier': SUPPLIER.name, "the supplier's price": /387[.,]40?\b/ })
  for (const name of ['Shipments', 'Production', 'Material']) {
    await tab(page, name)
    await neverSees(page, { 'the supplier': SUPPLIER.name })
  }
  await tab(page, 'Shipments')
  await expect(main(page)).toContainText('Pilot Roadways')
})

step('3.11', 'ERGO closes the order; it is read-only', async (browser) => {
  const page = await as(browser, 'ergoOfp', `/ofp/${state.orderId}`)
  await orderAction(page, 'Close order', 'Closed')
  for (const name of ['Edit order', 'Advance status', 'Put on hold', 'Close order']) await expect(button(main(page), name), name).toHaveCount(0)
  for (const t of ['Material', 'Production', 'Shipments']) {
    await tab(page, t)
    await expect(main(page).getByRole('button', { name: /^(Add|Edit)/ }), `nothing to change on ${t}`).toHaveCount(0)
  }
})

// ---------------------------------------------------------------- Part 4: checks across the whole run
// 4.4 (every reject, send-back and return asked for a reason) is checked where each happens: 1.5, 1.6, 1.9, 1.12,
// 2.2, 2.7, 2.11, 3.7. 4.7 (clear enough to use without help) is for the people walking it.

step('4.1', 'every hand-off reached the next person without a phone call', async (browser) => {
  const expected: [keyof typeof WHO, string[]][] = [
    ['ergoKam', [state.samplePoNumber!, state.productionPoNumber!]],
    ['customerNpd', [state.samplePoNumber!, state.npdNumber!]],
    ['supplierNpd', [state.npdNumber!]],
    ['ergoNpd', [state.npdNumber!]],
    ['ergoQuality', [state.npdNumber!]],
    ['customerQuality', [state.npdNumber!]],
    ['supplierOfp', [state.ofpNumber!]],
  ]
  const missing: string[] = []
  for (const [who, numbers] of expected) {
    const page = await as(browser, who)
    const res = await page.request.get('/api/notifications?page=0&size=200', { headers: { Authorization: `Bearer ${await accessToken(page.request)}` } })
    const all = JSON.stringify((await res.json()).items)
    for (const n of numbers) if (!all.includes(n)) missing.push(`${who}: nothing about ${n}`)
  }
  expect(missing, missing.join('\n')).toEqual([])
})

step('4.2', 'comments reach only the people meant to read them', async (browser) => {
  const posts = { internal: `Pilot internal note ${state.tag}`, customer: `Pilot note for the customer ${state.tag}`, supplier: `Pilot note for the supplier ${state.tag}` }
  const ergo = await as(browser, 'ergoNpd', `/npd/${state.npdId}`)
  for (const [audience, text] of [['Internal - ERGO only', posts.internal], ['Shared with customer', posts.customer], ['Shared with supplier', posts.supplier]] as const) {
    await tab(ergo, 'Comments')
    await pick(ergo, main(ergo), 'Who can read this', audience)
    await field(main(ergo), 'Write a comment').fill(text)
    await button(main(ergo), 'Post comment').click()
    await expect(main(ergo).getByText(text)).toBeVisible()
  }
  const fromSupplier = `Pilot note from the supplier ${state.tag}`
  const fromCustomer = `Pilot note from the customer ${state.tag}`
  for (const [who, text] of [['supplierNpd', fromSupplier], ['customerNpd', fromCustomer]] as const) {
    const page = await as(browser, who, `/npd/${state.npdId}`)
    await tab(page, 'Comments')
    await field(main(page), 'Write a comment').fill(text)
    await button(main(page), 'Post comment').click()
    await expect(main(page).getByText(text)).toBeVisible()
  }
  const supplier = await as(browser, 'supplierNpd', `/npd/${state.npdId}`)
  await tab(supplier, 'Comments')
  await expect(main(supplier)).toContainText(posts.supplier)
  await neverSees(supplier, { 'the internal note': posts.internal, "the customer's note": posts.customer, 'what the customer wrote': fromCustomer })
  const customer = await as(browser, 'customerNpd', `/npd/${state.npdId}`)
  await tab(customer, 'Comments')
  await expect(main(customer)).toContainText(posts.customer)
  await neverSees(customer, { 'the internal note': posts.internal, "the supplier's note": posts.supplier, 'what the supplier wrote': fromSupplier })
  await open(ergo, `/npd/${state.npdId}`)
  await tab(ergo, 'Comments')
  for (const text of [...Object.values(posts), fromSupplier, fromCustomer]) await expect(main(ergo), 'ERGO reads every side').toContainText(text)
})

step('4.3', "each person's dashboard opens (screenshots in the report, to judge by eye)", async (browser) => {
  for (const who of ['customerRfq', 'customerNpd', 'customerOfp', 'supplierRfq', 'supplierNpd', 'supplierOfp', 'ergoRfq', 'ergoKam', 'ergoNpd', 'ergoQuality', 'ergoOfp'] as const) {
    const page = await as(browser, who, '/')
    await expect(main(page).locator('h1').first()).toBeVisible()
    expect(await main(page).innerText(), who).not.toMatch(RAW_ERROR)
    await test.info().attach(`dashboard-${who}`, { body: await page.screenshot({ fullPage: true }), contentType: 'image/png' })
  }
})

step('4.5', 'the audit trail shows the pilot actions with names, times and reasons', async (browser) => {
  const page = await as(browser, 'admin', `/rfqs/${state.rfqId}`)
  await tab(page, 'Audit trail')
  const text = await main(page).innerText()
  expect(text, 'the reason given with the question').toContain('is the drawing revision A final')
  expect(text, 'times read dd/mm/yyyy').toMatch(/\d{2}\/\d{2}\/\d{4}/)
  const who = (await main(page).locator('tbody tr td:nth-child(2)').allInnerTexts()).map((w) => w.split('\n')[0].trim())
  expect(who.length).toBeGreaterThan(0)
  for (const w of who) expect(w, 'a person, not a role code').toMatch(/^(System|[A-Z][a-z]+( [A-Z][a-z]+)+)$/)
  await open(page, `/npd/${state.npdId}`)
  await tab(page, 'Audit trail')
  await expect(main(page), 'the rejection reason').toContainText('surface finish on the mounting face')
})

step('4.6', 'the management dashboard (screenshot in the report, to judge by eye)', async (browser) => {
  const page = await as(browser, 'management', '/')
  expect(await main(page).innerText()).not.toMatch(RAW_ERROR)
  await test.info().attach('dashboard-management', { body: await page.screenshot({ fullPage: true }), contentType: 'image/png' })
})
