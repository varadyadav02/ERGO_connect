// T12: the 45-step registration and suspension checklist (docs/TEST_CHECKLIST_SLICES_0-6.html), walked through the
// screens as the people it names. Changes data that the app cannot undo (suspensions, cancelled RFQs, a reset password):
// run it on a fresh demo seed, before pilot.spec.ts.
// Resumable: each finished step is kept in e2e/.auth/checklist-state.json and skipped on the next run. Delete that file
// for a clean walk (on a fresh seed only).
import fs from 'node:fs'
import path from 'node:path'
import { expect, test, type Browser, type Page } from '@playwright/test'
import { PASSWORD, RAW_ERROR, accessToken, bell, button, dialog, esc, field, main, pick, select, signInAs } from './support'

test.describe.configure({ mode: 'serial' })

const STATE_FILE = path.resolve(import.meta.dirname, '.auth', 'checklist-state.json')
interface State {
  done: string[]
  ids: Record<string, number>
  precisionQuotes?: number
}
const state: State = fs.existsSync(STATE_FILE) ? JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) : { done: [], ids: {} }
const save = () => fs.writeFileSync(STATE_FILE, JSON.stringify(state, null, 1))

const TRACTORS = 'Test Tractors'
const SPRINGS = 'Test Springs'

const WHO: Record<string, [string, string?]> = {
  management: ['management@ergo.dev'],
  admin: ['admin@ergo.dev'],
  rfq: ['rfq@ergo.dev', 'ERGO_RFQ'],
  kam: ['kam@ergo.dev'],
  quality: ['quality@ergo.dev'],
  ofp: ['ofp@ergo.dev'],
  acmeBuyer: ['buyer@acme.dev', 'CUSTOMER_RFQ'],
  bharatBuyer: ['buyer@bharat.dev'],
  precisionSales: ['sales@precision.dev'],
  precisionPlanner: ['planner@precision.dev'],
}

/** One signed-in tab per person, kept for the whole walk like a person's own browser. */
const tabs = new Map<string, Page>()
async function as(browser: Browser, who: string, route?: string): Promise<Page> {
  let page = tabs.get(who)
  if (!page || page.isClosed()) {
    const [email, role] = WHO[who]
    page = (await signInAs(browser, email, role)).page
    tabs.set(who, page)
  }
  if (route) await open(page, route)
  return page
}

/** Signs the person out of their tab and in again (a new session picks up what changed, e.g. a suspension). */
async function again(browser: Browser, who: string, route?: string): Promise<Page> {
  await tabs.get(who)?.context().close()
  tabs.delete(who)
  return as(browser, who, route)
}

async function open(page: Page, route: string) {
  await page.goto(route)
  await settle(page)
}

async function settle(page: Page) {
  await page.waitForLoadState('networkidle', { timeout: 15_000 }).catch(() => {})
  await expect(page.locator('.MuiCircularProgress-indeterminate, .MuiLinearProgress-indeterminate')).toHaveCount(0, { timeout: 15_000 })
}

const tab = (page: Page, name: string) => main(page).getByRole('tab', { name, exact: true })
/** The company tabs shown, in order. */
const tabNames = async (page: Page) => (await main(page).getByRole('tab').allInnerTexts()).map((t) => t.trim())
const companyRow = (page: Page, name: string) => main(page).getByRole('row').filter({ has: page.getByRole('link', { name, exact: true }) })

/** The value next to a label in a facts card. */
async function fact(page: Page, label: string): Promise<string> {
  const labelCell = main(page).locator('p').filter({ hasText: new RegExp(`^${esc(label)}$`) }).first()
  return (await labelCell.locator('xpath=following-sibling::*[1]').innerText()).trim()
}

async function openCompany(page: Page, name: string) {
  const id = state.ids[name]
  expect(id, `${name} is known (step 0.1 or the step that created it)`).toBeTruthy()
  await open(page, `/companies/${id}`)
  await expect(main(page).getByRole('heading', { name, exact: true })).toBeVisible()
}

async function confirmBox(page: Page, label: string) {
  const d = page.getByRole('dialog', { name: 'Please confirm' })
  await expect(d).toBeVisible()
  await button(d, label).click()
  await expect(d).toBeHidden()
}

/** A GET from the API as the person signed in on this tab (for checks the screen cannot make). */
async function apiGet(page: Page, url: string) {
  const res = await page.request.get(url, { headers: { Authorization: `Bearer ${await accessToken(page.request)}` } })
  return { status: res.status(), body: res.ok() ? await res.json() : await res.text() }
}

const FILES = path.resolve(import.meta.dirname, '.auth', 'checklist-files')
function file(name: string): string {
  fs.mkdirSync(FILES, { recursive: true })
  const at = path.join(FILES, name)
  fs.writeFileSync(at, '%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj 2 0 obj<</Type/Pages/Kids[]/Count 0>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n')
  return at
}

function step(id: string, title: string, body: (browser: Browser) => Promise<void>) {
  test(`${id} ${title}`, async ({ browser }) => {
    test.skip(state.done.includes(id), 'passed in an earlier run (delete checklist-state.json for a clean walk)')
    await body(browser)
    state.done.push(id)
    save()
  })
}

test.afterAll(async () => {
  for (const page of tabs.values()) await page.context().close().catch(() => {})
})

// ---------------------------------------------------------------- 0. Starting point

step('0.1', 'the app opens and the demo data is there', async (browser) => {
  const page = await as(browser, 'management')
  const list = page.waitForResponse((r) => new URL(r.url()).pathname === '/api/companies' && r.request().method() === 'GET')
  await open(page, '/companies')
  const companies: { id: number; profile: { name: string } }[] = await (await list).json()
  state.ids = { ...state.ids, ...Object.fromEntries(companies.map((c) => [c.profile.name, c.id])) }
  save()
  for (const name of ['Acme Automotive', 'Bharat Motors', 'Sahyadri Motors', 'Precision Castings', 'Shakti Forgings', 'Deccan Machining', 'Vindhya Tools']) {
    await expect(companyRow(page, name), name).toHaveCount(1)
  }
  await expect(companyRow(page, 'Deccan Machining')).toContainText('Suspended')
  await expect(companyRow(page, 'Vindhya Tools')).toContainText('Pending approval')
})

// ---------------------------------------------------------------- 1. RFQ prefix and company numbers (slice 1)

step('1.1', 'new companies get a number automatically', async (browser) => {
  const page = await as(browser, 'management', '/companies')
  const code = async (name: string) => (await companyRow(page, name).locator('td').first().innerText()).trim()
  expect(await code('Sahyadri Motors')).toBe('CUS-00001')
  expect(await code('Deccan Machining')).toBe('SUP-00001')
  expect(await code('Vindhya Tools')).toBe('SUP-00002')
  const codes = (await main(page).locator('tbody tr td:first-child').allInnerTexts()).map((c) => c.trim())
  expect(new Set(codes).size, `no two companies share a code: ${codes.join(', ')}`).toBe(codes.length)
})

step('1.2', 'the RFQ prefix is filled from the name, and can be changed', async (browser) => {
  const page = await as(browser, 'admin', '/companies')
  await button(page, 'New company').click()
  const d = dialog(page)
  await expect(select(d, 'Type')).toContainText('Customer')
  await field(d, 'Name').fill(TRACTORS)
  const created = page.waitForResponse((r) => new URL(r.url()).pathname === '/api/companies' && r.request().method() === 'POST')
  await button(d, 'Add company').click()
  const company = await (await created).json()
  await expect(d).toBeHidden()
  state.ids[TRACTORS] = company.id
  save()
  expect(company.code, 'the next customer number').toBe('CUS-00002')
  await openCompany(page, TRACTORS)
  await expect(main(page)).toContainText('CUS-00002')
  expect(await fact(page, 'RFQ prefix'), 'made from the name').toMatch(/^TT[A-Z0-9]{0,4}$/)
  await button(main(page), 'Edit').click()
  await field(dialog(page), 'RFQ prefix').fill('TTR')
  await button(dialog(page), 'Save').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  expect(await fact(page, 'RFQ prefix'), 'ERGO can change it').toBe('TTR')
})

step('1.3', 'an edit cannot wipe the prefix', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await button(main(page), 'Edit').click()
  await field(dialog(page), 'RFQ prefix').fill('')
  await button(dialog(page), 'Save').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  await button(main(page), 'Edit').click()
  await expect(field(dialog(page), 'RFQ prefix'), 'an empty prefix keeps the current one').toHaveValue('TTR')
  await button(dialog(page), 'Cancel').click()
  expect(await fact(page, 'RFQ prefix')).toBe('TTR')
})

step('1.4', 'RFQ numbers still use the prefix', async (browser) => {
  const page = await as(browser, 'acmeBuyer', '/rfqs')
  const numbers = (await main(page).locator('tbody tr td:first-child').allInnerTexts()).map((n) => n.trim())
  expect(numbers.length).toBeGreaterThan(0)
  for (const n of numbers) expect(n).toMatch(/^AA-\d{4}-\d{3,}$/)
})

// ---------------------------------------------------------------- 2. General and Contacts tabs (slice 2)

step('2.1', 'the General tab shows the new fields', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Acme Automotive')
  expect(await fact(page, 'Business type')).toBe('OEM')
  for (const label of ['Short or trading name', 'Year established', 'Number of employees', 'Industries served', 'Registered address', 'Registration or tax number']) {
    expect(await fact(page, label), label).not.toBe('—')
  }
  await tab(page, 'Contacts').click()
  await settle(page)
  expect(await fact(page, 'Job title'), 'the main contact has a job title').not.toBe('—')
})

step('2.2', 'the Contacts tab names one person per role', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Acme Automotive')
  await tab(page, 'Contacts').click()
  await settle(page)
  const holder = async (role: string) =>
    (await main(page).getByRole('row').filter({ has: page.getByRole('cell', { name: role, exact: true }) }).locator('td').nth(1).innerText()).trim()
  expect(await holder('Quality')).toBe('Amit Verma')
  expect(await holder('Logistics')).toBe('Neha Kulkarni')
  const main_ = await fact(page, 'Name')
  expect(main_).toBe('Alice Iyer')
  for (const role of ['Commercial', 'Accounts', 'Management']) expect(await holder(role), role).toBe(main_)
})

step('2.3', 'a role can hold only one person', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await tab(page, 'Contacts').click()
  await settle(page)
  await button(main(page), 'Edit contacts').click()
  const d = dialog(page)
  await button(d, 'Add contact').click()
  await button(d, 'Add contact').click()
  const names = field(d, 'Name')
  const emails = field(d, 'Email')
  await names.nth(0).fill('Contact One')
  await emails.nth(0).fill('one@testtractors.dev')
  await names.nth(1).fill('Contact Two')
  await emails.nth(1).fill('two@testtractors.dev')
  await expect(select(d, 'Quality'), 'one choice per role').toHaveCount(1)
  await pick(page, d, 'Quality', 'Contact One')
  await pick(page, d, 'Quality', 'Contact Two')
  await expect(select(d, 'Quality'), 'choosing a second person replaces the first').toContainText('Contact Two')
  await pick(page, d, 'Accounts', 'Contact One')
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  const holder = async (role: string) =>
    (await main(page).getByRole('row').filter({ has: page.getByRole('cell', { name: role, exact: true }) }).locator('td').nth(1).innerText()).trim()
  expect(await holder('Quality')).toBe('Contact Two')
  expect(await holder('Accounts')).toBe('Contact One')
  // the save itself refuses two people for one role, whatever the screen sends
  const id = state.ids[TRACTORS]
  const current = (await apiGet(page, `/api/companies/${id}/contacts`)).body
  const token = await accessToken(page.request)
  const res = await page.request.put(`/api/companies/${id}/contacts`, {
    headers: { Authorization: `Bearer ${token}` },
    data: {
      version: current.version,
      mainContactRoles: [],
      contacts: current.contacts.map((c: { id: number; name: string; email: string }) => ({ id: c.id, name: c.name, jobTitle: null, email: c.email, phone: null, roles: ['QUALITY'] })),
    },
  })
  expect(res.status(), `two people for Quality: ${await res.text()}`).toBeGreaterThanOrEqual(400)
  expect(res.status()).toBeLessThan(500)
})

step('2.4', 'Send for approval refuses and names what is missing', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  const status = main(page).getByText(/^Still needed:/)
  await expect(status).toBeVisible()
  const needed = await status.innerText()
  for (const item of ['business type', 'registered address', 'registration or tax number', 'main contact', 'certificates (or none)', 'signed NDA']) {
    expect(needed, item).toContain(item)
  }
  await button(main(page), 'Send for approval').click()
  await confirmBox(page, 'Confirm')
  const refused = main(page).getByRole('alert').filter({ hasText: 'Fill in before sending for approval' })
  await expect(refused).toBeVisible()
  for (const item of ['business type', 'signed NDA']) await expect(refused).toContainText(item)
  await expect(main(page)).toContainText('Draft')
})

step('2.5', 'Approve is offered only for a complete pending company', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Vindhya Tools')
  await expect(main(page).getByText(/^Still needed:/)).toHaveCount(0)
  for (const name of ['Approve', 'Ask for info', 'Reject']) await expect(button(main(page), name), name).toBeVisible()
})

step('2.6', 'a company corrects its own basic details, but cannot empty a required one', async (browser) => {
  const page = await as(browser, 'acmeBuyer', '/company')
  await button(main(page), 'Edit').click()
  const d = dialog(page)
  await field(d, 'Primary contact phone').fill('+91 98200 55501')
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  await tab(page, 'Contacts').click()
  await settle(page)
  expect(await fact(page, 'Phone')).toBe('+91 98200 55501')
  await button(main(page), 'Edit').click()
  await field(dialog(page), 'City').fill('')
  await button(dialog(page), 'Save').click()
  await expect(dialog(page).getByRole('alert'), 'emptying the city is refused').toBeVisible()
  await expect(dialog(page)).toBeVisible()
  await button(dialog(page), 'Cancel').click()
})

step('2.7', 'a company cannot see other companies', async (browser) => {
  const page = await as(browser, 'acmeBuyer')
  await open(page, `/companies/${state.ids['Bharat Motors']}`)
  const text = await main(page).innerText()
  expect(text).not.toContain('Bharat')
  expect(text, 'no access, or not found').toMatch(/access denied|not found|no access|not allowed|does not exist/i)
  expect(text).not.toMatch(RAW_ERROR)
})

// ---------------------------------------------------------------- 3. Process, Quality and Compliance tabs (slice 3)

step('3.1', 'the supplier tabs are filled', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Precision Castings')
  await tab(page, 'Process').click()
  await settle(page)
  for (const label of ['Manufacturing processes', 'Materials', 'Factories', 'Machines', 'Shifts per day', 'Spare capacity', 'Subcontracted processes']) {
    expect(await fact(page, label), label).not.toBe('—')
  }
  await tab(page, 'Quality').click()
  await settle(page)
  const certificate = main(page).getByRole('row').filter({ hasText: /issued by .+, valid until \d{2}\/\d{2}\/\d{4}/ })
  expect(await certificate.count(), 'certificates with type, number, issuer, validity and file').toBeGreaterThan(0)
  for (const label of ['PPAP levels', 'Rejection rate', 'On-time delivery']) expect(await fact(page, label), label).not.toBe('—')
  await tab(page, 'Compliance').click()
  await settle(page)
  await expect(main(page).getByRole('row').filter({ hasText: 'Signed NDA' })).not.toHaveCount(0)
})

step('3.2', 'customers are not asked supplier-only things', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Acme Automotive')
  await tab(page, 'Process').click()
  await settle(page)
  for (const label of ['Machines', 'Shifts per day', 'Spare capacity', 'Factories']) await expect(main(page).getByText(label, { exact: true }), label).toHaveCount(0)
  await tab(page, 'Quality').click()
  await settle(page)
  for (const label of ['PPAP levels', 'Rejection rate', 'On-time delivery']) await expect(main(page).getByText(label, { exact: true }), label).toHaveCount(0)
  expect(await main(page).getByRole('row').filter({ hasText: /issued by/ }).count(), 'certificates are there').toBeGreaterThan(0)
  await tab(page, 'Compliance').click()
  await settle(page)
  await expect(main(page).getByRole('row').filter({ hasText: 'Signed NDA' })).not.toHaveCount(0)
})

step('3.3', 'the certificate types list', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await tab(page, 'Quality').click()
  await settle(page)
  await button(main(page), 'Add file').click()
  const d = dialog(page)
  await expect(select(d, 'What')).toContainText('Certificate')
  await select(d, 'Certificate type').click()
  const options = (await page.getByRole('option').allInnerTexts()).map((o) => o.trim())
  // the list is sorted by code, so compare the set
  expect([...options].sort()).toEqual(['AS9100', 'IATF 16949', 'ISO 13485', 'ISO 14001', 'ISO 45001', 'ISO 50001', 'ISO 9001', 'NADCAP'])
  await page.keyboard.press('Escape')
  await button(d, 'Cancel').click()
})

step('3.4', 'an expired certificate shows red and still counts', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await tab(page, 'Quality').click()
  await settle(page)
  await button(main(page), 'Add file').click()
  const d = dialog(page)
  await pick(page, d, 'Certificate type', 'ISO 9001')
  await field(d, 'Number').fill('TT-ISO-9001-EXP')
  await field(d, 'Issued by').fill('Checklist Certification')
  await field(d, 'Valid until').fill('2025-06-30')
  await d.locator('input[type="file"]').setInputFiles(file('tt-iso9001-expired.pdf'))
  await button(d, 'Add file').click()
  await expect(d).toBeHidden()
  await settle(page)
  const row = main(page).getByRole('row').filter({ hasText: 'TT-ISO-9001-EXP' })
  await expect(row).toContainText('valid until 30/06/2025')
  await expect(row.getByText('Expired', { exact: true })).toBeVisible()
  await page.reload()
  await settle(page)
  await expect(main(page).getByText(/^Still needed:/)).not.toContainText('certificates')
})

step('3.5', '"none" counts as an answer, and contradicts a certificate', async (browser) => {
  const page = await as(browser, 'admin', '/companies')
  // a fresh supplier with no certificate: "none" is accepted and answers the question
  await button(page, 'New company').click()
  const d = dialog(page)
  await pick(page, d, 'Type', 'Supplier')
  await field(d, 'Name').fill(SPRINGS)
  const created = page.waitForResponse((r) => new URL(r.url()).pathname === '/api/companies' && r.request().method() === 'POST')
  await button(d, 'Add company').click()
  state.ids[SPRINGS] = (await (await created).json()).id
  save()
  await openCompany(page, SPRINGS)
  await expect(main(page).getByText(/^Still needed:/)).toContainText('certificates (or none)')
  await tab(page, 'Quality').click()
  await settle(page)
  await button(main(page), 'Edit quality').click()
  await dialog(page).getByLabel('The company has no certificates').check()
  await button(dialog(page), 'Save').click()
  await expect(dialog(page)).toBeHidden()
  await page.reload()
  await settle(page)
  await expect(main(page).getByText(/^Still needed:/)).not.toContainText('certificates')
  await tab(page, 'Quality').click()
  await settle(page)
  // a certificate on top of "none" is refused
  await button(main(page), 'Add file').click()
  const f = dialog(page)
  await pick(page, f, 'Certificate type', 'ISO 9001')
  await field(f, 'Number').fill('TS-ISO-1')
  await field(f, 'Issued by').fill('Checklist Certification')
  await field(f, 'Valid until').fill('2027-12-31')
  await f.locator('input[type="file"]').setInputFiles(file('ts-iso9001.pdf'))
  await button(f, 'Add file').click()
  await expect(f.getByRole('alert'), 'a certificate contradicts "none"').toBeVisible()
  await button(f, 'Cancel').click()
  // and "none" on top of a certificate (Test Tractors has the expired one from 3.4)
  await openCompany(page, TRACTORS)
  await tab(page, 'Quality').click()
  await settle(page)
  await button(main(page), 'Edit quality').click()
  await dialog(page).getByLabel('The company has no certificates').check()
  await button(dialog(page), 'Save').click()
  await expect(dialog(page).getByRole('alert'), '"none" contradicts a certificate').toBeVisible()
  await button(dialog(page), 'Cancel').click()
})

step('3.6', 'a removed file is gone and cannot be downloaded', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await tab(page, 'Quality').click()
  await settle(page)
  const before = (await apiGet(page, `/api/companies/${state.ids[TRACTORS]}/registration`)).body
  const removed = before.files.find((f: { fileName: string }) => f.fileName === 'tt-iso9001-expired.pdf')
  expect(removed).toBeTruthy()
  await button(main(page), 'Remove tt-iso9001-expired.pdf').click()
  await confirmBox(page, 'Remove')
  await settle(page)
  await expect(main(page).getByText('tt-iso9001-expired.pdf')).toHaveCount(0)
  const download = await apiGet(page, `/api/companies/${state.ids[TRACTORS]}/registration/files/${removed.id}/content`)
  expect(download.status, 'the removed file cannot be downloaded').toBeGreaterThanOrEqual(400)
})

step('3.7', 'registration files are not in the document library', async (browser) => {
  const page = await as(browser, 'admin', '/documents')
  // the certificate and NDA files of a seeded supplier and customer, and the one added in 3.4
  const names = new Set(['tt-iso9001-expired.pdf'])
  for (const company of ['Precision Castings', 'Acme Automotive']) {
    const { body } = await apiGet(page, `/api/companies/${state.ids[company]}/registration`)
    for (const f of body.files as { fileName: string }[]) names.add(f.fileName)
  }
  expect(names.size, 'the seed has registration files').toBeGreaterThan(2)
  const text = await main(page).innerText()
  // every page of the library (the screen has no search box), not only the first
  for (let p = 0; ; p++) {
    const { body } = await apiGet(page, `/api/documents?page=${p}&size=100`)
    const blob = JSON.stringify(body.items)
    for (const name of names) {
      expect(blob.includes(JSON.stringify(name)), `library page ${p} holds ${name}`).toBe(false)
      expect(text.includes(name), `the library screen shows ${name}`).toBe(false)
    }
    if ((p + 1) * 100 >= body.totalElements) break
  }
})

step('3.8', 'ERGO Quality sees the supplier tabs only, never Financial', async (browser) => {
  const page = await as(browser, 'quality')
  await openCompany(page, 'Precision Castings')
  expect(await tabNames(page)).toEqual(['General', 'Contacts', 'Process', 'Quality', 'Compliance'])
  await openCompany(page, 'Acme Automotive')
  expect(await tabNames(page)).toEqual(['General', 'Contacts'])
})

step('3.9', 'customers and suppliers never see the internal tabs', async (browser) => {
  const page = await as(browser, 'precisionSales', '/company')
  expect(await tabNames(page)).toEqual(['General', 'Contacts'])
})

// ---------------------------------------------------------------- 4. Financial tab (slice 4)

step('4.1', 'Management sees Financial everywhere', async (browser) => {
  const page = await as(browser, 'management')
  for (const name of ['Acme Automotive', 'Precision Castings', 'Sahyadri Motors', 'Deccan Machining', 'Vindhya Tools']) {
    await openCompany(page, name)
    await tab(page, 'Financial').click()
    await settle(page)
    expect(await fact(page, 'Annual turnover'), `${name} turnover`).toMatch(/\d{4}: [A-Z]{3} [\d,]+/)
    expect(await fact(page, 'Payment terms'), `${name} payment terms`).not.toBe('—')
    if (name === 'Acme Automotive' || name === 'Sahyadri Motors') {
      for (const label of ['Approved credit limit', 'Credit period', 'Business model']) expect(await fact(page, label), `${name} ${label}`).not.toBe('—')
    } else {
      for (const label of ['Main customers', 'Product liability insurance']) expect(await fact(page, label), `${name} ${label}`).not.toBe('—')
    }
  }
})

step('4.2', 'whoever registered the company sees Financial, other ERGO users do not', async (browser) => {
  const page = await as(browser, 'admin')
  for (const name of ['Sahyadri Motors', 'Deccan Machining']) {
    await openCompany(page, name)
    expect(await tabNames(page), name).toContain('Financial')
  }
  for (const name of ['Acme Automotive', 'Precision Castings']) {
    await openCompany(page, name)
    expect(await tabNames(page), name).not.toContain('Financial')
  }
})

step('4.3', 'the same rule for ERGO RFQ', async (browser) => {
  const page = await as(browser, 'rfq')
  await openCompany(page, 'Vindhya Tools')
  expect(await tabNames(page)).toContain('Financial')
  await openCompany(page, 'Sahyadri Motors')
  expect(await tabNames(page)).not.toContain('Financial')
})

step('4.4', 'KAM, Quality and OFP never see Financial', async (browser) => {
  for (const who of ['kam', 'quality', 'ofp']) {
    const page = await as(browser, who)
    for (const name of ['Acme Automotive', 'Bharat Motors', 'Sahyadri Motors', 'Precision Castings', 'Vindhya Tools']) {
      await open(page, `/companies/${state.ids[name]}`)
      expect(await tabNames(page), `${who} on ${name}`).not.toContain('Financial')
    }
  }
})

step('4.5', 'money always has a currency', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  await tab(page, 'Financial').click()
  await settle(page)
  await button(main(page), 'Edit financial').click()
  const d = dialog(page)
  await button(d, 'Add year').click()
  await field(d, 'Year').fill(String(new Date().getFullYear() - 1))
  await field(d, 'Amount').fill('25000000')
  let saved = false
  page.on('request', (r) => {
    if (r.method() === 'PUT' && r.url().endsWith('/financial')) saved = true
  })
  await button(d, 'Save').click()
  await page.waitForTimeout(500)
  await expect(d, 'not saved without a currency').toBeVisible()
  if (saved) await expect(d.getByRole('alert')).toBeVisible()
  // the server refuses it as well, whatever the screen does
  const current = (await apiGet(page, `/api/companies/${state.ids[TRACTORS]}/financial`)).body
  const res = await page.request.put(`/api/companies/${state.ids[TRACTORS]}/financial`, {
    headers: { Authorization: `Bearer ${await accessToken(page.request)}` },
    data: { version: current.version, details: { ...current.details, turnover: [{ year: new Date().getFullYear() - 1, amount: 25000000, currencyId: null }] } },
  })
  expect(res.status(), `a turnover without currency: ${await res.text()}`).toBe(400)
  await pick(page, d, 'Currency', 'INR')
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  expect(await fact(page, 'Annual turnover')).toMatch(/INR 2,50,00,000/)
})

step('4.6', 'whoever filled the financial data cannot approve; Management can', async (browser) => {
  const page = await as(browser, 'admin')
  await openCompany(page, TRACTORS)
  // the rest of the registration, so nothing is missing
  await button(main(page), 'Edit').click()
  const d = dialog(page)
  await pick(page, d, 'Business type', 'Manufacturer')
  const profile: [string, string][] = [
    ['Address line 1', '12 Tractor Road'], ['City', 'Pune'], ['State', 'Maharashtra'], ['Country', 'India'], ['Postal code', '411001'],
    ['Registration or tax number', '27AAACT1234T1Z5'], ['Primary contact name', 'Ravi Test'], ['Primary contact job title', 'Purchase Head'],
    ['Primary contact email', 'ravi@testtractors.dev'], ['Primary contact phone', '+91 98000 00001'],
  ]
  for (const [label, value] of profile) await field(d, label).fill(value)
  await button(d, 'Save').click()
  await expect(d).toBeHidden()
  await settle(page)
  await tab(page, 'Contacts').click()
  await settle(page)
  await button(main(page), 'Edit contacts').click()
  for (const role of ['Commercial', 'Logistics', 'Management']) await pick(page, dialog(page), role, /^Main contact/)
  await button(dialog(page), 'Save').click()
  await expect(dialog(page)).toBeHidden()
  await tab(page, 'Quality').click()
  await settle(page)
  await button(main(page), 'Edit quality').click()
  await dialog(page).getByLabel('The company has no certificates').check()
  await button(dialog(page), 'Save').click()
  await expect(dialog(page)).toBeHidden()
  await tab(page, 'Compliance').click()
  await settle(page)
  await button(main(page), 'Add file').click()
  await expect(select(dialog(page), 'What')).toContainText('Signed NDA')
  await field(dialog(page), 'Date signed').fill('2026-12-01')
  await dialog(page).locator('input[type="file"]').setInputFiles(file('tt-nda.pdf'))
  await button(dialog(page), 'Add file').click()
  await expect(dialog(page)).toBeHidden()
  await page.reload()
  await settle(page)
  await expect(main(page).getByText(/^Still needed:/), 'Test Tractors is complete').toHaveCount(0)
  await button(main(page), 'Send for approval').click()
  await confirmBox(page, 'Confirm')
  await settle(page)
  await expect(main(page)).toContainText('Pending approval')
  await expect(button(main(page), 'Approve'), 'the admin who filled it cannot approve').toHaveCount(0)
  const management = await as(browser, 'management')
  await openCompany(management, TRACTORS)
  await expect(button(main(management), 'Approve'), 'Management did not enter its financial data').toBeVisible()
})

/** Starts "Login as" on the Users page for the user with this email; the admin's tab then acts as that user. */
async function loginAs(page: Page, email: string, reason: string, tabName = 'ERGO', companyName?: string) {
  await open(page, '/admin/users')
  await main(page).getByRole('tab', { name: new RegExp(`^${tabName}`) }).click()
  if (companyName) await pick(page, main(page), `Select ${tabName === 'Customers' ? 'customer' : 'supplier'} company`, new RegExp(`^${esc(companyName)}`))
  await main(page).getByRole('row').filter({ hasText: email }).getByRole('button', { name: 'Login as' }).click()
  await field(dialog(page), 'Reason').fill(reason)
  await button(dialog(page), 'Log in as this user').click()
  await page.waitForURL((u) => u.pathname === '/')
  await expect(page.getByRole('status').filter({ hasText: 'Logged in as' })).toBeVisible()
}

async function exitLoginAs(page: Page) {
  await button(page.getByRole('status').filter({ hasText: 'Logged in as' }), 'Exit').click()
  await page.waitForURL('**/admin/users')
  await expect(page.getByRole('status').filter({ hasText: 'Logged in as' })).toHaveCount(0)
}

step('4.7', 'Financial is not visible through "Login as"', async (browser) => {
  const page = await as(browser, 'admin')
  await loginAs(page, 'management@ergo.dev', 'checklist: financial check')
  await open(page, `/companies/${state.ids['Acme Automotive']}`)
  expect(await tabNames(page)).not.toContain('Financial')
  const financial = await apiGet(page, `/api/companies/${state.ids['Acme Automotive']}/financial`)
  expect(financial.status, 'the server refuses it too').toBeGreaterThanOrEqual(400)
  await exitLoginAs(page)
})

// ---------------------------------------------------------------- 5. Management alerts (2-3 Dec)

step('5.1', 'Management is told when an Admin resets a Manager password', async (browser) => {
  const admin = await as(browser, 'admin', '/admin/users')
  await main(admin).getByRole('row').filter({ hasText: 'management@ergo.dev' }).getByRole('button', { name: 'Reset password' }).click()
  await confirmBox(admin, 'Reset password')
  const issued = admin.getByRole('dialog', { name: 'Temporary password' })
  const temporary = await field(issued, 'Temporary password').inputValue()
  expect(temporary.length).toBeGreaterThan(8)
  await button(issued, 'Done').click()
  // the reset signed Management out everywhere: sign in with the temporary password and choose ErgoDev#2026 again
  await tabs.get('management')?.context().close()
  tabs.delete('management')
  const context = await browser.newContext()
  const page = await context.newPage()
  await page.goto('/login')
  await page.locator('input[name="email"]').fill('management@ergo.dev')
  await page.locator('input[name="password"]').fill(temporary)
  await button(page, 'Sign in').click()
  await page.waitForURL('**/change-password')
  await page.locator('input[name="currentPassword"]').fill(temporary)
  await page.locator('input[name="newPassword"]').fill(PASSWORD)
  await page.locator('input[name="confirmPassword"]').fill(PASSWORD)
  await button(page, 'Change password').click()
  await page.waitForURL((u) => u.pathname === '/')
  tabs.set('management', page)
  const notices = await bell(page)
  expect(notices).toContain('password reset')
  expect(notices).toContain('Asha Admin')
})

step('5.2', '"Login as" a Manager is announced with the reason', async (browser) => {
  const admin = await as(browser, 'admin')
  await loginAs(admin, 'management@ergo.dev', 'checklist test')
  await exitLoginAs(admin)
  const notices = await bell(await as(browser, 'management', '/'))
  expect(notices).toContain('checklist test')
  expect(notices).toContain('Asha Admin')
})

step('5.3', '"Login as" anyone else tells nobody', async (browser) => {
  const management = await as(browser, 'management', '/')
  const count = async () => (await apiGet(management, '/api/notifications?page=0&size=1')).body.totalElements as number
  const before = await count()
  const admin = await as(browser, 'admin')
  await loginAs(admin, 'buyer@acme.dev', 'checklist: buyer view', 'Customers', 'Acme Automotive')
  await exitLoginAs(admin)
  expect(await count(), 'no new notice for Management').toBe(before)
})

step('5.4', 'decisions are refused in "Login as"', async (browser) => {
  const page = await as(browser, 'admin')
  await loginAs(page, 'management@ergo.dev', 'checklist: decision check')
  await openCompany(page, 'Vindhya Tools')
  await expect(button(main(page), 'Suspend')).toHaveCount(0)
  if (await button(main(page), 'Approve').count()) {
    await button(main(page), 'Approve').click()
    await button(dialog(page), 'Approve').click()
    await expect(dialog(page).getByRole('alert'), 'approving in "Login as" is refused').toBeVisible()
    await button(dialog(page), 'Cancel').click()
  }
  await page.reload()
  await settle(page)
  await expect(main(page)).toContainText('Pending approval')
  await exitLoginAs(page)
})

// ---------------------------------------------------------------- 6. Suspension (slices 5 and 6), in order

step('6.1', 'only Management can suspend', async (browser) => {
  for (const who of ['admin', 'kam']) {
    const page = await as(browser, who, '/companies')
    await expect(companyRow(page, 'Bharat Motors'), who).toHaveCount(1)
    await expect(button(companyRow(page, 'Bharat Motors'), 'Suspend'), who).toHaveCount(0)
  }
  const page = await as(browser, 'management', '/companies')
  await expect(button(companyRow(page, 'Bharat Motors'), 'Suspend')).toBeVisible()
})

step('6.2', 'lifting a suspension needs a reason', async (browser) => {
  const page = await as(browser, 'management', '/suppliers')
  await main(page).getByRole('tab', { name: 'Suspended' }).click()
  await settle(page)
  const deccan = companyRow(page, 'Deccan Machining')
  await expect(deccan).toContainText('Suspended: Re-audit overdue')
  await button(deccan, 'Lift suspension').click()
  const d = dialog(page)
  await button(d, 'Lift suspension').click()
  await expect(d, 'an empty reason is refused').toBeVisible()
  await field(d, 'Reason').fill('   ')
  await button(d, 'Lift suspension').click()
  await expect(d.getByRole('alert'), 'a blank reason is refused').toBeVisible()
  await field(d, 'Reason').fill('checklist: lifted')
  await button(d, 'Lift suspension').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(companyRow(page, 'Deccan Machining')).toHaveCount(0)
  await main(page).getByRole('tab', { name: 'Approved suppliers' }).click()
  await settle(page)
  await expect(companyRow(page, 'Deccan Machining')).toContainText('Active')
  await expect(companyRow(page, 'Deccan Machining')).not.toContainText('Suspended')
  expect(await bell(await as(browser, 'rfq', '/')), 'ERGO hears that the suspension was lifted').toContain('Deccan Machining')
})

step('6.3', 'the preview before suspending a supplier', async (browser) => {
  // what the supplier has open before (compared in 6.6)
  const sales = await as(browser, 'precisionSales', '/quotes')
  state.precisionQuotes = (await apiGet(sales, '/api/quotes?page=0&size=100')).body.total
  save()
  const page = await as(browser, 'management')
  await openCompany(page, 'Precision Castings')
  await button(main(page), 'Suspend').click()
  const d = dialog(page)
  await expect(d).toContainText('If suspended now: 1 quotation waiting for the customer withdrawn; 4 supplier quotes taken back.')
  await expect(d).toContainText('This cannot be undone')
  await expect(field(d, 'Reason')).toHaveAttribute('required', '')
  await button(d, 'Cancel').click()
  await expect(main(page)).toContainText('Active')
})

step('6.4', 'suspend the supplier', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Precision Castings')
  await button(main(page), 'Suspend').click()
  await field(dialog(page), 'Reason').fill('checklist: quality audit failed')
  await button(dialog(page), 'Suspend').click()
  await expect(dialog(page)).toBeHidden()
  await settle(page)
  await expect(main(page)).toContainText('Suspended: checklist: quality audit failed')
  const notices = await bell(await as(browser, 'rfq', '/'))
  expect(notices, 'ERGO hears about the suspension').toContain('Precision Castings')
  expect(notices, 'and about the RFQ it changed').toContain('AA-2026-007')
})

step('6.5', 'the customer sees a withdrawn quotation, never why', async (browser) => {
  const page = await as(browser, 'acmeBuyer', '/rfqs')
  await main(page).getByRole('row').filter({ hasText: 'AA-2026-007' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  await tab(page, 'Quotation').click()
  await settle(page)
  await expect(main(page)).toContainText('Withdrawn by ERGO')
  const text = await main(page).innerText()
  for (const hidden of ['Precision', 'quality audit']) expect(text, hidden).not.toContain(hidden)
  expect(text).not.toMatch(/suspen/i)
  for (const name of ['Approve', 'Reject', 'Put on hold', 'Correction required']) await expect(button(main(page), name), name).toHaveCount(0)
  const notices = await bell(page)
  expect(notices).toContain('AA-2026-007')
  expect(notices).not.toMatch(/suspen|Precision|quality audit/i)
})

step('6.6', 'the supplier can still sign in; its undecided quotes are gone; it is not told why', async (browser) => {
  const page = await again(browser, 'precisionSales', '/quotes')
  const now = (await apiGet(page, '/api/quotes?page=0&size=100')).body.total
  expect(now, 'the 4 undecided quotes left its list').toBe((state.precisionQuotes ?? 0) - 4)
  for (const route of ['/', '/quotes']) {
    await open(page, route)
    expect(await main(page).innerText(), route).not.toMatch(/suspen|quality audit/i)
  }
  expect(await bell(page)).not.toMatch(/suspen|quality audit/i)
})

step('6.7', 'running work goes on with the suspended supplier', async (browser) => {
  const page = await as(browser, 'precisionPlanner', '/npd/mine')
  await main(page).getByRole('row').filter({ hasText: 'ACM-KNUCKLE-01' }).first().click()
  await page.waitForURL(/\/npd\/\d+$/)
  await settle(page)
  await tab(page, 'Activities').click()
  await settle(page)
  const row = main(page).getByRole('row').filter({ has: page.getByRole('button', { name: 'Update progress' }) }).first()
  await button(row, 'Update progress').click()
  await pick(page, dialog(page), 'Status', 'In progress')
  await field(dialog(page), 'Remarks').fill('checklist: running work continues')
  await button(dialog(page), 'Save').click()
  await expect(dialog(page), 'the update is accepted').toBeHidden()
  await settle(page)
  await expect(main(page)).toContainText('checklist: running work continues')
})

step('6.8', 'no new work with the suspended supplier', async (browser) => {
  const page = await as(browser, 'rfq', '/rfqs')
  await main(page).getByRole('row').filter({ hasText: 'AA-2026-004' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  await tab(page, 'Parts & suppliers').click()
  await settle(page)
  await page.getByRole('checkbox', { name: 'Select ACM-LINK-06 to send' }).check()
  await button(page, 'Send 1 selected part to suppliers').click()
  const d = dialog(page)
  await d.getByRole('combobox', { name: 'Suppliers (choose one or several)' }).click()
  const options = (await page.getByRole('option').allInnerTexts()).join(' | ')
  expect(options, 'a suspended supplier is not offered').not.toContain('Precision Castings')
  expect(options).toContain('Shakti Forgings')
  expect(options, 'Deccan is back since 6.2').toContain('Deccan Machining')
  await page.keyboard.press('Escape')
  await button(d, 'Cancel').click()
})

step('6.9', "the withdrawn quotation's parts are back for reissue", async (browser) => {
  const page = await as(browser, 'rfq', '/rfqs')
  await main(page).getByRole('row').filter({ hasText: 'AA-2026-007' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  await tab(page, 'Parts & suppliers').click()
  await settle(page)
  const chips = (await main(page).locator('.MuiChip-label').allInnerTexts()).join(' | ')
  test.info().annotations.push({ type: 'observed', description: `AA-2026-007 parts: ${chips}` })
  expect(chips, 'nothing of Precision stays selected').not.toMatch(/Precision Castings:[^|]*\(selected\)/)
  expect(chips, 'nothing waits for the customer').not.toMatch(/on hold/i)
})

step('6.10', 'the preview before suspending a customer', async (browser) => {
  const page = await as(browser, 'management')
  await openCompany(page, 'Bharat Motors')
  await button(main(page), 'Suspend').click()
  const d = dialog(page)
  await expect(d).toContainText('If suspended now: 4 RFQs cancelled.')
  await field(d, 'Reason').fill('checklist: payment overdue')
  await button(d, 'Suspend').click()
  await expect(d).toBeHidden()
  await settle(page)
  await expect(main(page)).toContainText('Suspended: checklist: payment overdue')
})

step('6.11', 'a suspended customer can sign in but start nothing new', async (browser) => {
  const page = await again(browser, 'bharatBuyer', '/rfqs')
  const status = async (number: string) => (await main(page).getByRole('row').filter({ hasText: number }).locator('td').nth(3).innerText()).trim()
  for (const n of ['BM-2026-001', 'BM-2026-002', 'BM-2026-003', 'BM-2026-004']) expect(await status(n), n).toBe('Cancelled')
  expect(await status('BM-2026-005')).not.toBe('Cancelled')
  expect(await status('BM-2026-006')).not.toBe('Cancelled')
  await expect(button(main(page), 'New RFQ')).toHaveCount(0)
  await main(page).getByRole('row').filter({ hasText: 'BM-2026-002' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  await expect(button(main(page), 'Clone')).toHaveCount(0)
  await expect(button(main(page), /Submit/)).toHaveCount(0)
  expect(await main(page).innerText()).not.toMatch(/payment overdue|suspen/i)
})

step('6.12', 'the audit trail carries the reason', async (browser) => {
  const page = await as(browser, 'management', '/rfqs')
  await main(page).getByRole('row').filter({ hasText: 'BM-2026-002' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  await tab(page, 'Audit trail').click()
  await settle(page)
  const row = main(page).getByRole('row').filter({ hasText: 'The customer was suspended' })
  await expect(row.first()).toBeVisible()
  await expect(row.first()).toContainText(/CANCELLED|Cancelled/)
  expect(await main(page).innerText(), "Management's own words stay on the company").not.toContain('payment overdue')
})

step('6.13', 'lifting restores nothing but allows new work', async (browser) => {
  const management = await as(browser, 'management')
  await openCompany(management, 'Bharat Motors')
  await button(main(management), 'Lift suspension').click()
  await field(dialog(management), 'Reason').fill('checklist: payment received')
  await button(dialog(management), 'Lift suspension').click()
  await expect(dialog(management)).toBeHidden()
  await settle(management)
  await expect(main(management)).toContainText('Active')
  const page = await again(browser, 'bharatBuyer', '/rfqs')
  for (const n of ['BM-2026-001', 'BM-2026-002', 'BM-2026-003', 'BM-2026-004']) {
    expect((await main(page).getByRole('row').filter({ hasText: n }).locator('td').nth(3).innerText()).trim(), n).toBe('Cancelled')
  }
  await expect(button(main(page), 'New RFQ')).toBeVisible()
  await main(page).getByRole('row').filter({ hasText: 'BM-2026-002' }).click()
  await page.waitForURL(/\/rfqs\/\d+$/)
  await settle(page)
  const from = page.url()
  await button(main(page), 'Clone').click()
  await confirmBox(page, 'Create draft')
  await page.waitForURL((u) => /\/rfqs\/\d+$/.test(u.pathname) && u.href !== from)
  await settle(page)
  await expect(main(page)).toContainText('Draft')
})

step('6.14', 'a suspended company gets no new users', async (browser) => {
  for (const who of ['admin', 'management']) {
    const page = await as(browser, who)
    await openCompany(page, 'Precision Castings')
    await expect(button(main(page), 'Add user'), who).toHaveCount(0)
  }
  const page = await as(browser, 'admin', '/admin/users?tab=supplier')
  await pick(page, main(page), 'Select supplier company', /^Precision Castings/)
  await expect(button(main(page), 'Add employee')).toBeDisabled()
  await expect(main(page)).toContainText('Only an approved (active) company can have users.')
})

step('6.15', 'the Suppliers page tabs', async (browser) => {
  const page = await as(browser, 'management', '/suppliers')
  await main(page).getByRole('tab', { name: 'Suspended' }).click()
  await settle(page)
  await expect(companyRow(page, 'Precision Castings')).toContainText('Suspended: checklist: quality audit failed')
  await expect(companyRow(page, 'Deccan Machining')).toHaveCount(0)
})
