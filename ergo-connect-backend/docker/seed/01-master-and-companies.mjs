// Phase 1: master data, exchange rates, full company profiles, extra companies and users, phone numbers.
import { PERSONA, attempt, call, get, log, monthsAgo, upload } from './lib.mjs'

const MATERIALS = [
  ['EN19', 'EN19 alloy steel (42CrMo4)', 'BS 970 709M40', 'EN19'],
  ['C45', 'C45 medium carbon steel', 'IS 1570 Part 2', 'C45'],
  ['20MNCR5', '20MnCr5 case-hardening steel', 'DIN EN 10084', '20MnCr5'],
  ['SAE8620', 'SAE 8620 case-hardening steel', 'SAE J404', '8620'],
  ['SAE4140', 'SAE 4140 chromoly steel', 'ASTM A29', '4140'],
  ['EN24', 'EN24 nickel-chrome-moly steel', 'BS 970 817M40', 'EN24'],
  ['AISI316', 'Stainless steel 316L', 'ASTM A240', '316L'],
  ['ADC12', 'Aluminium die-casting alloy ADC12', 'JIS H5302', 'ADC12'],
  ['SG500', 'Ductile iron SG 500/7', 'IS 1865', 'SG 500/7'],
  ['FG260', 'Grey cast iron FG 260', 'IS 210', 'FG 260'],
]
const PROCESSES = [
  ['CNC-MILL', 'CNC milling', 'INHOUSE'], ['VMC-DRILL', 'VMC drilling and tapping', 'INHOUSE'], ['GRIND', 'Cylindrical grinding', 'INHOUSE'],
  ['SHOT-BLAST', 'Shot blasting', 'INHOUSE'], ['MAGNAFLUX', 'Magnetic particle inspection (NDT)', 'OUTSOURCED'], ['DEBURR', 'Deburring and cleaning', 'INHOUSE'],
  ['WELD-FAB', 'Weld fabrication', 'MIXED'], ['DIE-CAST', 'Pressure die casting', 'INHOUSE'], ['SAND-CAST', 'Sand casting', 'INHOUSE'],
  ['FETTLING', 'Fettling and finishing', 'INHOUSE'], ['BROACH', 'Broaching', 'INHOUSE'], ['PHOSPHATE', 'Phosphating', 'OUTSOURCED'],
]
const COATINGS = [
  ['ZN-NI', 'Zinc-nickel plating', 'ISO 19598, 720 h salt spray'], ['E-COAT', 'Cathodic electrocoat', '20-25 micron'], ['PHOS-OIL', 'Phosphate and oil', 'IS 3618'],
  ['BLACK-OX', 'Black oxide', 'MIL-DTL-13924'], ['HDG', 'Hot-dip galvanising', 'IS 4759'], ['CHROME', 'Hard chrome plating', '25 micron'], ['ANODIZE', 'Anodising type II', 'MIL-A-8625'],
]
const PAYMENT_TERMS = [
  ['NET45', 'Net 45 days', 'Payment 45 days from invoice'], ['NET60', 'Net 60 days', 'Payment 60 days from invoice'],
  ['ADV30', '30% advance, 70% on delivery', '30% with order, balance within 7 days of delivery'], ['LC-SIGHT', 'Letter of credit at sight', 'Irrevocable LC payable at sight'],
]
const SHIPMENT_MODES = [['ROAD-FTL', 'Road - full truck load'], ['ROAD-LTL', 'Road - part load'], ['AIR', 'Air freight'], ['SEA-FCL', 'Sea - full container'], ['SEA-LCL', 'Sea - consolidated'], ['RAIL', 'Rail'], ['COURIER', 'Express courier']]

const PROFILES = {
  1: { name: 'ERGO', businessType: 'SERVICE_PROVIDER', primaryContactJobTitle: 'Administrator', addressLine1: 'Plot 24, Hinjewadi Phase 2', addressLine2: 'Rajiv Gandhi Infotech Park', city: 'Pune', state: 'Maharashtra', country: 'India', postalCode: '411057', taxId: '27AAECE1234F1Z5', website: 'https://www.ergo-connect.example', primaryContactName: 'Asha Admin', primaryContactEmail: 'admin@ergo.dev', primaryContactPhone: '+91 20 4100 2000' },
  2: { name: 'Acme Automotive', businessType: 'OEM', shortName: 'Acme', yearEstablished: 1994, employeeCount: 850, industries: 'Passenger cars, light commercial vehicles', primaryContactJobTitle: 'Purchase Manager', addressLine1: 'Gat No. 412, Chakan MIDC', addressLine2: 'Phase 3', city: 'Pune', state: 'Maharashtra', country: 'India', postalCode: '410501', taxId: '27AABCA4455K1ZV', website: 'https://www.acme-auto.example', primaryContactName: 'Alice Iyer', primaryContactEmail: 'buyer@acme.dev', primaryContactPhone: '+91 21 3567 8800' },
  3: { name: 'Bharat Motors', businessType: 'OEM', primaryContactJobTitle: 'Purchase Manager', addressLine1: '17, Industrial Area Sector 4', addressLine2: 'Bawal', city: 'Rewari', state: 'Haryana', country: 'India', postalCode: '123501', taxId: '06AAACB7788M1Z2', website: 'https://www.bharat-motors.example', primaryContactName: 'Bala Nair', primaryContactEmail: 'buyer@bharat.dev', primaryContactPhone: '+91 1284 266 100' },
  4: { name: 'Precision Castings', businessType: 'MANUFACTURER', primaryContactJobTitle: 'Sales Manager', addressLine1: 'Survey 88, GIDC Estate', addressLine2: 'Metoda', city: 'Rajkot', state: 'Gujarat', country: 'India', postalCode: '360021', taxId: '24AAFCP3321R1ZK', website: 'https://www.precision-castings.example', primaryContactName: 'Prakash Shah', primaryContactEmail: 'sales@precision.dev', primaryContactPhone: '+91 281 278 4400' },
  5: { name: 'Shakti Forgings', businessType: 'MANUFACTURER', primaryContactJobTitle: 'Sales Manager', addressLine1: 'B-52, Focal Point Phase 8', addressLine2: 'Industrial Area', city: 'Ludhiana', state: 'Punjab', country: 'India', postalCode: '141010', taxId: '03AAHCS9012P1ZQ', website: 'https://www.shakti-forgings.example', primaryContactName: 'Sunil Patel', primaryContactEmail: 'sales@shakti.dev', primaryContactPhone: '+91 161 267 5500' },
}
const NEW_COMPANIES = [
  { code: 'SAHYADRI-MOTORS', type: 'CUSTOMER', approve: true, profile: { name: 'Sahyadri Motors', businessType: 'OEM', primaryContactJobTitle: 'Sourcing Head', addressLine1: '3rd Floor, Auto Cluster Building', addressLine2: 'Pimpri', city: 'Pune', state: 'Maharashtra', country: 'India', postalCode: '411018', taxId: '27AACCS5566L1Z8', website: 'https://www.sahyadri-motors.example', primaryContactName: 'Meera Joshi', primaryContactEmail: 'buyer@sahyadri.dev', primaryContactPhone: '+91 20 2745 6600' } },
  { code: 'DECCAN-MACHINING', type: 'SUPPLIER', approve: true, profile: { name: 'Deccan Machining', businessType: 'MANUFACTURER', primaryContactJobTitle: 'Sales Manager', addressLine1: 'Plot 9, Bommasandra Industrial Area', addressLine2: 'Anekal Taluk', city: 'Bengaluru', state: 'Karnataka', country: 'India', postalCode: '560099', taxId: '29AAGCD7788H1ZP', website: 'https://www.deccan-machining.example', primaryContactName: 'Ramesh Rao', primaryContactEmail: 'sales@deccan.dev', primaryContactPhone: '+91 80 2783 9900' } },
  { code: 'VINDHYA-TOOLS', type: 'SUPPLIER', approve: false, profile: { name: 'Vindhya Tools', businessType: 'MANUFACTURER', primaryContactJobTitle: 'Proprietor', addressLine1: 'Unit 14, Mandideep Industrial Area', addressLine2: 'Obedullaganj Road', city: 'Bhopal', state: 'Madhya Pradesh', country: 'India', postalCode: '462046', taxId: '23AAKCV1190B1ZS', website: 'https://www.vindhya-tools.example', primaryContactName: 'Anil Tiwari', primaryContactEmail: 'info@vindhya-tools.example', primaryContactPhone: '+91 755 267 1200' } },
]
const NEW_USERS = [
  { company: 'SAHYADRI-MOTORS', persona: 'sahyadriBuyer', firstName: 'Meera', lastName: 'Joshi', email: 'buyer@sahyadri.dev', mobile: '+91 98220 11201', roles: ['CUSTOMER_RFQ'] },
  { company: 'SAHYADRI-MOTORS', persona: 'sahyadriNpd', firstName: 'Nikhil', lastName: 'Kale', email: 'npd@sahyadri.dev', mobile: '+91 98220 11203', roles: ['CUSTOMER_NPD'] },
  { company: 'SAHYADRI-MOTORS', persona: 'sahyadriOfp', firstName: 'Pooja', lastName: 'Bhosale', email: 'logistics@sahyadri.dev', mobile: '+91 98220 11204', roles: ['CUSTOMER_OFP'] },
  { company: 'DECCAN-MACHINING', persona: 'deccan', firstName: 'Ramesh', lastName: 'Rao', email: 'sales@deccan.dev', mobile: '+91 98450 11202', roles: ['SUPPLIER_RFQ'] },
  { company: 'BHARAT-MOTORS', persona: 'bharatNpd', firstName: 'Sanjay', lastName: 'Malhotra', email: 'npd@bharat.dev', mobile: '+91 98110 21205', roles: ['CUSTOMER_NPD'] },
  { company: 'BHARAT-MOTORS', persona: 'bharatOfp', firstName: 'Rekha', lastName: 'Chauhan', email: 'logistics@bharat.dev', mobile: '+91 98110 21206', roles: ['CUSTOMER_OFP'] },
  { company: 'BHARAT-MOTORS', persona: 'bharatQc', firstName: 'Vivek', lastName: 'Sethi', email: 'quality@bharat.dev', mobile: '+91 98110 21207', roles: ['CUSTOMER_QUALITY'] },
  { company: 'SHAKTI-FORGE', persona: 'shaktiNpd', firstName: 'Gurpreet', lastName: 'Singh', email: 'tooling@shakti.dev', mobile: '+91 98150 31208', roles: ['SUPPLIER_NPD'] },
  { company: 'SHAKTI-FORGE', persona: 'shaktiOfp', firstName: 'Harjit', lastName: 'Kaur', email: 'planner@shakti.dev', mobile: '+91 98150 31209', roles: ['SUPPLIER_OFP'] },
  { company: 'SHAKTI-FORGE', persona: 'shaktiQa', firstName: 'Manpreet', lastName: 'Gill', email: 'qa@shakti.dev', mobile: '+91 98150 31210', roles: ['SUPPLIER_QUALITY'] },
  { company: 'SHAKTI-FORGE', persona: 'shaktiQa2', firstName: 'Anmol', lastName: 'Dhillon', email: 'qa2@shakti.dev', mobile: '+91 98150 31211', roles: ['SUPPLIER_QUALITY'] },
  { company: 'PRECISION-CAST', persona: 'precQa2', firstName: 'Anita', lastName: 'Rao', email: 'qa2@precision.dev', mobile: '+91 98250 30031', roles: ['SUPPLIER_QUALITY'] },
]
const MOBILES = {
  'admin@ergo.dev': '+91 98900 10001', 'management@ergo.dev': '+91 98900 10002', 'rfq@ergo.dev': '+91 98900 10003', 'quality@ergo.dev': '+91 98900 10004',
  'kam@ergo.dev': '+91 98900 10005', 'buyer@acme.dev': '+91 98220 20006', 'buyer@bharat.dev': '+91 98110 20007', 'sales@precision.dev': '+91 98250 30008',
  'sales@shakti.dev': '+91 98150 30009', 'ofp@ergo.dev': '+91 98900 10010', 'npd@ergo.dev': '+91 98900 10011', 'npd@acme.dev': '+91 98220 20012',
  'logistics@acme.dev': '+91 98220 20013', 'quality@acme.dev': '+91 98220 20014', 'account@acme.dev': '+91 98220 20015', 'tooling@precision.dev': '+91 98250 30016',
  'planner@precision.dev': '+91 98250 30017', 'qa@precision.dev': '+91 98250 30018', 'lead@precision.dev': '+91 98250 30019', 'management@acme.dev': '+91 98220 20020',
}

// Every contact role needs one responsible person before a company can be sent for approval (decision D2). The main
// contact holds the roles nobody else does; Acme and Precision name their own people for quality and logistics.
const CONTACT_ROLES = ['COMMERCIAL', 'QUALITY', 'ACCOUNTS', 'LOGISTICS', 'MANAGEMENT']
const EXTRA_CONTACTS = {
  2: [{ name: 'Amit Verma', jobTitle: 'Quality Manager', email: 'quality@acme.dev', phone: '+91 98220 20014', roles: ['QUALITY'] },
    { name: 'Neha Kulkarni', jobTitle: 'Logistics Lead', email: 'logistics@acme.dev', phone: '+91 98220 20013', roles: ['LOGISTICS'] }],
  4: [{ name: 'Lakshmi Menon', jobTitle: 'Head of Quality', email: 'qa@precision.dev', phone: '+91 98250 30018', roles: ['QUALITY'] },
    { name: 'Prakash Jadhav', jobTitle: 'Production Planner', email: 'planner@precision.dev', phone: '+91 98250 30017', roles: ['LOGISTICS'] }],
}

async function nameContacts(label, who, id) {
  const { version, contacts } = await get(who, `/companies/${id}/contacts`)
  if (contacts.length) return // a save replaces the whole list: a second run leaves it as it is
  const extra = EXTRA_CONTACTS[id] ?? []
  const named = new Set(extra.flatMap((c) => c.roles))
  await attempt(`contacts ${label}`, who, 'PUT', `/companies/${id}/contacts`,
    { version, mainContactRoles: CONTACT_ROLES.filter((r) => !named.has(r)), contacts: extra })
}

// ERGO Quality's audit report: a supplier needs one before it can be sent for approval (client question 14). The two
// suppliers from before the rule get one too, so no demo supplier shows "Still needed: audit report".
async function auditReport(company) {
  if ((await get('quality', `/companies/${company.id}/assessments`)).items.length) return
  const audit = { assessmentDate: monthsAgo(1), auditType: 'ON_SITE', auditor: 'Kiran Kumar (ERGO Quality)', recommendation: 'APPROVE',
    findings: 'Process capability and calibration records reviewed on site. Minor finding: gauge labels incomplete; corrective action agreed.' }
  await upload('quality', `/companies/${company.id}/assessments`, { content: `%PDF-1.4
% ${company.profile.name} audit report
`, name: `${company.profile.name.toLowerCase().replaceAll(' ', '-')}-audit-report.pdf`, type: 'application/pdf' },
    { assessment: new Blob([JSON.stringify(audit)], { type: 'application/json' }) })
}

// Process, Quality and Compliance items (client items 22-40): what a company needs before it can be sent for approval.
async function register(label, who, company) {
  const { version, details, files } = await get(who, `/companies/${company.id}/registration`)
  const processes = (await get(who, '/master-data/processes/options')).map((o) => o.id)
  const materials = (await get(who, '/master-data/materials/options')).map((o) => o.id)
  const supplier = company.type === 'SUPPLIER'
  await attempt(`registration ${label}`, who, 'PUT', `/companies/${company.id}/registration`, { version, details: { ...details,
    ...(supplier ? { processIds: processes.slice(0, 3), noSubcontracting: true, materialIds: materials.slice(0, 2),
      factories: [{ name: 'Plant 1', address: company.profile.addressLine1, city: company.profile.city, country: company.profile.country }],
      machines: [{ machine: 'VMC', make: 'BFW', capacity: '800 x 500 mm', quantity: 4 }, { machine: 'CNC lathe', make: 'Ace', capacity: 'dia 250 mm', quantity: 6 }],
      shiftsPerDay: 2, spareCapacity: '25 %', partSizeRange: '10 - 400 mm', partWeightRange: '0.1 - 20 kg',
      inspectionEquipment: 'CMM, profile projector, hardness tester', ppapLevels: [1, 2, 3], rejectionPpm: 180, onTimePercent: 96.5 }
      : { productsBought: 'Forged and machined brackets, housings and shafts', yearlyVolume: '200 000 pieces' }),
    noCertificates: false, msme: supplier, msmeNumber: supplier ? 'UDYAM-MH-00-0000001' : null } })
  if (files.length) return // a second run adds no second set
  const add = (info, name) => upload(who, `/companies/${company.id}/registration/files`, { content: `%PDF-1.4
% ${company.profile.name} ${name}
`, name, type: 'application/pdf' }, { info: new Blob([JSON.stringify(info)], { type: 'application/json' }) })
  const iso = (await get(who, '/master-data/certificate-types/options')).find((o) => o.code === 'ISO9001').id
  await add({ kind: 'CERTIFICATE', certificateTypeId: iso, certificateNo: `QMS-${company.id}`, issuedBy: 'TUV', validUntil: '2028-03-31' }, 'iso-9001.pdf')
  await add({ kind: 'NDA', signedOn: monthsAgo(2) }, 'signed-nda.pdf')
}

// Financial items (client items 14-21): entered by whoever registered the company, or by Management for one from before.
async function financial(label, who, company) {
  const { version, files } = await get(who, `/companies/${company.id}/financial`)
  const inr = (await get(who, '/master-data/currencies/options')).find((o) => o.code === 'INR').id
  const terms = await get(who, '/master-data/payment-terms/options')
  const term = (terms.find((o) => o.code === 'NET45') ?? terms[0])?.id ?? null
  const year = new Date().getFullYear()
  const supplier = company.type === 'SUPPLIER'
  await attempt(`financial ${label}`, who, 'PUT', `/companies/${company.id}/financial`, { version, details: {
    turnover: [{ year: year - 3, amount: 74000000, currencyId: inr }, { year: year - 2, amount: 82000000, currencyId: inr }, { year: year - 1, amount: 95000000, currencyId: inr }], paymentTermId: term,
    creditLimit: supplier ? null : 5000000, creditCurrencyId: supplier ? null : inr, creditDays: supplier ? null : 45, businessModel: supplier ? null : 'BUY_AND_RESELL',
    mainCustomers: supplier ? [{ name: 'Konkan Tractors', sharePercent: 35 }, { name: 'Malwa Pumps', sharePercent: 20 }] : [],
    insured: supplier ? true : null, insurer: supplier ? 'New India Assurance' : null, insuranceCover: supplier ? 20000000 : null,
    insuranceCurrencyId: supplier ? inr : null, insuranceValidUntil: supplier ? '2028-03-31' : null } })
  if (files.length) return // a second run adds no second file
  await upload(who, `/companies/${company.id}/financial/files`, { content: `%PDF-1.4
% ${company.profile.name} financial statement
`, name: 'financial-statement.pdf', type: 'application/pdf' }, { info: new Blob([JSON.stringify({ kind: 'FINANCIAL_STATEMENT' })], { type: 'application/json' }) })
}

async function masterEntries(list) {
  return new Set((await get('admin', `/master-data/${list}`)).map((e) => e.code))
}

export async function run() {
  // master data
  const add = async (list, rows) => {
    const have = await masterEntries(list)
    let n = 0
    for (const [code, name, ...rest] of rows) {
      if (have.has(code)) continue
      const fields = list === 'materials' ? { specification: rest[0], grade: rest[1] } : list === 'processes' ? { processType: rest[0] }
        : list === 'coatings' ? { specification: rest[0] } : list === 'payment-terms' ? { description: rest[0] } : {}
      if (await attempt(`master ${list} ${code}`, 'admin', 'POST', `/master-data/${list}`, { code, name, active: true, fields })) n++
    }
    return n
  }
  const counts = [
    await add('materials', MATERIALS), await add('processes', PROCESSES), await add('coatings', COATINGS),
    await add('payment-terms', PAYMENT_TERMS), await add('shipment-modes', SHIPMENT_MODES),
  ]
  log(`  master data: +${counts[0]} materials, +${counts[1]} processes, +${counts[2]} coatings, +${counts[3]} payment terms, +${counts[4]} shipment modes`)

  // exchange rates: month-end style rates for the last 6 months (to INR)
  const currencies = await get('admin', '/master-data/currencies')
  const id = Object.fromEntries(currencies.map((c) => [c.code, c.id]))
  const existing = await get('admin', '/master-data/exchange-rates')
  const base = { USD: 83.1, EUR: 90.4, RMB: 11.5 }
  let rates = 0
  for (let m = 5; m >= 0; m--) {
    for (const [code, rate] of Object.entries(base)) {
      const date = monthsAgo(m)
      if (existing.some((r) => r.from.code === code && r.to.code === 'INR' && r.rateDate === date)) continue
      const drift = 1 + (Math.sin(m * 1.7 + code.length) * 0.012)
      if (await attempt('rate', 'admin', 'POST', '/master-data/exchange-rates', { fromCurrencyId: id[code], toCurrencyId: id.INR, rateDate: date, rate: Math.round(rate * drift * 100) / 100, source: 'RBI reference rate' })) rates++
    }
  }
  log(`  exchange rates: +${rates}`)

  // companies
  let companies = await get('admin', '/companies')
  for (const c of companies) {
    const profile = PROFILES[c.id]
    if (!profile) continue
    await attempt(`profile ${c.code}`, 'admin', 'PUT', `/companies/${c.id}`, profile)
    if (c.type === 'ERGO') continue
    await nameContacts(c.code, 'admin', c.id)
    await register(c.code, 'admin', { ...c, profile })
    if (c.id <= 5) await financial(c.code, 'mgmt', { ...c, profile }) // the demo companies from before have no registrant
    if (c.type === 'SUPPLIER') await auditReport({ ...c, profile })
  }
  // New companies get automatic numbers (CUS-00001 / SUP-00001), so they are found again by name. Each starts as a
  // draft, is sent for approval and (when nc.approve) approved by ERGO Management, the only approver.
  for (const nc of NEW_COMPANIES) {
    if (companies.some((c) => c.profile.name === nc.profile.name)) continue
    const actor = nc.approve ? 'admin' : 'rfq'
    const created = await attempt(`company ${nc.code}`, actor, 'POST', '/companies', { type: nc.type, profile: nc.profile })
    if (!created) continue
    await nameContacts(nc.code, actor, created.id)
    await register(nc.code, actor, created)
    await financial(nc.code, actor, created)
    if (nc.type === 'SUPPLIER') await auditReport(created)
    const sent = await attempt(`send ${nc.code} for approval`, actor, 'POST', `/companies/${created.id}/send-for-approval`)
    if (sent && nc.approve) await attempt(`approve ${nc.code}`, 'mgmt', 'POST', `/companies/${created.id}/approve`, { comment: 'Vendor audit completed, approved.' })
  }
  companies = await get('admin', '/companies')
  // The script's own keys, resolved by name: company codes are numbers (CUS-00001 / SUP-00001) on any database V48
  // has renumbered.
  const KEYS = [['ERGO', 'ERGO'], ['ACME-AUTO', 'Acme Automotive'], ['BHARAT-MOTORS', 'Bharat Motors'],
    ['PRECISION-CAST', 'Precision Castings'], ['SHAKTI-FORGE', 'Shakti Forgings'],
    ...NEW_COMPANIES.map((nc) => [nc.code, nc.profile.name])]
  const cid = {}
  for (const [key, name] of KEYS) {
    const found = companies.find((c) => c.profile.name === name)
    if (found) cid[key] = found.id
  }
  log(`  companies: ${companies.length} (${companies.filter((c) => c.status === 'PENDING_APPROVAL').length} pending approval)`)

  // users: phone numbers for everyone, plus one buyer / one supplier for the two new companies
  const users = await get('admin', '/users')
  for (const u of users) {
    if (MOBILES[u.email] && !u.mobile) await attempt(`mobile ${u.email}`, 'admin', 'PUT', `/users/${u.id}`, { firstName: u.firstName, lastName: u.lastName, email: u.email, mobile: MOBILES[u.email] })
  }
  for (const nu of NEW_USERS) {
    let user = users.find((u) => u.email === nu.email)
    if (!user) {
      const created = await attempt(`user ${nu.email}`, 'admin', 'POST', '/users', { firstName: nu.firstName, lastName: nu.lastName, email: nu.email, mobile: nu.mobile, companyId: cid[nu.company], roles: nu.roles, defaultRole: nu.roles[0] })
      user = created?.user
    }
    if (user) PERSONA[nu.persona] = { id: user.id, cid: cid[nu.company], ctype: companies.find((c) => c.id === cid[nu.company]).type, role: nu.roles[0] }
  }
  // the key account manager looks after three customers
  await attempt('kam accounts', 'admin', 'PUT', '/users/5/accounts', { customerIds: [cid['ACME-AUTO'], cid['BHARAT-MOTORS'], cid['SAHYADRI-MOTORS']].filter(Boolean) })
  log(`  users: ${(await get('admin', '/users')).length} (phones added; ${NEW_USERS.length} added for the newer and smaller companies)`)
  return { companyIds: { ergo: cid.ERGO, acme: cid['ACME-AUTO'], bharat: cid['BHARAT-MOTORS'], sahyadri: cid['SAHYADRI-MOTORS'], precision: cid['PRECISION-CAST'], shakti: cid['SHAKTI-FORGE'], deccan: cid['DECCAN-MACHINING'] } }
}
