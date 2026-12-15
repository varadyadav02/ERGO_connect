# ERGO Connect: deep test plan (every function, every corner)

Written 2026-12-10 on `sprint-5-demo` (eb1e613). **Status: approved 2026-12-10 with the recommended answers** (Playwright yes; prod dump yes, at T10; Critical/High fixed inside each chunk, Medium/Low at the end; JaCoCo yes). **Done: T0 to T13 (see docs/DEEP_TEST_FINDINGS.md; T11 to T13 on 2026-12-11). End batch: DT-001, 003, 015 to 021 closed (DT-020/021 on 2026-12-11 evening); DT-006 fixed 2026-12-15; open: DT-002 and DT-017 (client questions, written up in "ERGO Connect - Two Questions for ERGO (15 Dec 2026).pdf").**

## 1. Where we start

| What exists | Size | Gap |
|---|---|---|
| Backend tests (`./mvnw verify`) | 971 tests in 114 files, all green on 4 Dec | Written module by module. Nothing proves that *every* endpoint has been tried by *every* role. |
| Adversarial QA campaign | Oct 2026: RFQ, quotation, NPD, OFP, production PO, module switches | It ran before registration slices 0-6, suspension, Management alerts and the numbers guard were built. |
| Security pass 8p | ZAP scans, local and on prod, 0 FAIL (Nov) | It ran on build cd5137c, so everything built since then is unscanned. |
| Frontend | Lint and build only. **0 automated tests, no test runner.** | Only checked through manual browser walks (Oct) and the 45-step slice 0-6 checklist (not yet run). |
| Coverage measurement | None (no JaCoCo). | Nobody knows which lines and branches have never run. |
| Upgrade path | V44, V48 and V51 upgrade tests use synthetic data. | V48 (company renumbering, cannot be undone) has never run against a copy of the real production data. |
| Load, backup, email | k6 local run (Oct); restore drill authored, never run; SMTP on prod | All three were done on old builds. |

**What we are testing:**

| Area | Size |
|---|---|
| Backend endpoints | 235, in 25 controllers |
| Roles | 18 (17 active) |
| Workflow status enums | 16 (RFQ, quote, customer quote, NPD stage, sample PO, production PO, order, packaging, inspection, NCR, CAPA, deviation, company, plan, activity, validation) |
| Scheduled jobs | 3 (access refresh every 5 s, overdue reminders 06:00, deviation expiry 02:00) |
| Flyway migrations | 53 |
| Frontend pages | 41, in 11 feature folders |

## 2. How we test: sweeps first, then hand-written cases

Writing hundreds of tests by hand would take too long and still miss corners. Instead, we add a few **generic sweep tests** that read the app's own list of endpoints at run time and try each one from every angle.

- A new endpoint is swept automatically.
- A new endpoint fails the build until someone classifies it. `ModuleSwitchFacadeTests` already works this way.

The hand-written tests then cover what a sweep cannot: business rules, numbers, time and races.

Every new test stays in the suite permanently, so the testing keeps paying off after this campaign.

**Findings** go into `docs/DEEP_TEST_FINDINGS.md`. Each one gets an ID (DT-001...), a severity, steps to repeat it, the expected and actual result, and a status.

| Severity | Meaning | When it's fixed |
|---|---|---|
| **Critical** | Data from another company, hidden prices or margins leak; a refused action succeeds; data is lost | At once, inside the chunk |
| **High** | A wrong workflow state; an action missing its audit row; a crash on valid input | Inside the chunk |
| **Medium** | Wrong error code or message; a missing UI guard where the server still refuses | Batched at the end |
| **Low** | Wording, layout, cosmetic | Batched at the end |

Each fix goes through the usual loop: test reproduces it → fix → `security-reviewer` → green verify → commit. Commits go to `sprint-5-demo` and are pushed to both remotes when you say.

## 3. The chunks (one sitting each, in this order)

### T0: Baseline and inventory
- Clean full `./mvnw verify`. It needs about 4.5 GB of free RAM. Then lint and build the frontend.
- Add the **JaCoCo** coverage plugin (test-only, no runtime change) and produce a report of lines and branches per module. Every package under 70% branch coverage goes on the gap list.
- An **endpoint inventory test** lists all 235 mappings from Spring at run time and writes `target/endpoints.csv` (method, path, controller, module). Every later sweep reads this list.
- Map each endpoint to the tests that call it, to give a list of endpoints no test touches.

**Exit:** the coverage report, the untouched-endpoint list and the first draft of the findings file.

### T1: Authentication sweep (every endpoint × every kind of caller)
For each of the 235 endpoints, call it as each of these callers:
- **anonymous** → expect 401
- an **expired token**, a token **signed with another key**, a token with **alg=none**, and a **tampered role claim** → expect 401
- a **deactivated user**, a user of a **deactivated or pending company** → expect refused
- a user with **no active role** → expect refused

Plus the hand-written auth flows:
- login, 2FA codes (wrong, expired, reused), forgot and reset password (expired or reused token), change password, lockout, all three rate limiters
- role select, logout (old token dead?), the permissions-version filter after a role edit
- cookie flags and security headers on every response
- shadow login: may act, but every approve or decide is refused; Management is alerted

### T2: Role-sheet sweep (every endpoint × 18 roles)
- Every endpoint is called as all 18 roles. The result must match the role sheet: none, view, act or approve, from `AccessPolicy`.
- Every write endpoint is also tried with each module switched to **V** and to **NV** for each role.
- Done when every (endpoint, role) pair matches. A pair the sheet does not describe fails the test until it is classified.

### T3: Company-scope and record-ID sweep (two-layer access, SRS §8.2)
**Fixture:**
- two customer companies, two supplier companies, a KAM assigned to one customer only
- one record of each kind per company: RFQ, quote, customer quote, NPD, sample PO, production PO, order, shipment, inspection, NCR, deviation, document, comment, notification, registration tabs, financial tab

**Checks:**
- Every `{id}` endpoint is called with the *other* company's IDs. Expect 403 or 404, never 200, and no difference in the error that would reveal whether the record exists.
- Every list and search endpoint: no foreign rows, and the **total counts** do not include foreign rows either. A total that counts other companies' records leaks them too.
- File-content endpoints (documents, RFQ item files, registration files) with foreign file IDs.
- The KAM: assigned customer is visible, unassigned customer is refused.

### T4: Hidden-data leak scanner
- Seed **sentinel values** that cannot appear by chance: target price `777.77`, margin `13.13`, internal note text `INTERNAL-SENTINEL-1`, competitor supplier name `Shakti` seen by another supplier, supplier names seen by the customer.
- As every **customer** and **supplier** role, call every GET endpoint and also read:
  - the notifications and comments they receive
  - the dashboards
  - the documents list
  - the audit views they can open
  - the **emails** sent to them (captured in the test mail box)
- Search the whole JSON, keys **and values**, for any sentinel. Searching values catches a leak even under a renamed field.

This turns the non-negotiable "never expose to external roles" into one test that covers every response.

### T5: Workflow state machines
- For each of the 16 status enums, list every (state × action) pair:
  - **Allowed pairs:** succeed, write exactly one audit row (and a version row where §15.4 says so), and notify the right people only.
  - **Refused pairs:** 409, with **no side effect at all** (no row, no audit, no notification, no email).
- Reasons required for reopen, reject and send-back are tried as null, empty, spaces, invisible characters only, and at the length limit plus one.
- Approval rights apart from edit rights: someone who can edit but not approve is refused on every approve action.
- RFQ → NPD stays manual: no path converts it automatically.
- A long run through every module, RFQ → quotation → NPD → sample → production PO → order → shipment → POD → closure, once per project kind. Each stage is checked against SRS §14 and `docs/FLOW_ALIGNMENT.md`.

### T6: Input validation, numbers and files
**Every request field** gets these values:
- null and empty
- maximum length and length plus one
- unicode, emoji, right-to-left text, invisible characters
- negative, zero and huge money values (`@Digits`), `1E+2147483647`
- dates in the far past and far future, and end before start
- an unknown enum value, unknown extra fields, a duplicate code
- the wrong currency, or a money row with no currency

**Files:**
- 0 bytes, exactly 50 MB, 50 MB plus 1 byte
- an extension that does not match the contents
- names with `../`, unicode names, very long names
- the same file uploaded twice

**Search and paging:**
- page −1 and page 10 000
- size 0 and size 10 000
- sort on an unknown column
- search text with `%`, `_`, `'` and backslash (SQL wildcards must not match everything)

### T7: Side effects across modules
- **Every write is audited.** The sweep counts `audit_logs` rows before and after each successful write and fails any write that adds none. The append-only trigger is tried with UPDATE and DELETE.
- **Suspension, from every angle:**
  - every "start new work" path passes `requireOpenForNewWork`
  - running work continues
  - the counts in the impact preview match what actually happens
  - lifting the suspension restores everything
- Notifications are never sent to inactive users, suspended companies or roles that cannot view the record.
- Comments and documents attached to records the reader cannot see are refused.
- The module switch at NV hides the module from every path: lists, dashboards, notifications, scheduled jobs, search.

### T8: Concurrency, repeats and numbering
- Two users approve, submit or decide the same record at the same moment: exactly one wins and the other gets a clean 409.
- The same submit is sent twice (double click): one record, not two.
- Numbers are generated in parallel (RFQ, quote, order and PO numbers, company codes after V48): no gaps that matter, no duplicates.
- Every versioned entity: an update with a stale version is refused.

### T9: Time and scheduled jobs
- Overdue reminders and deviation expiry exactly at the edge (23:59 and 00:00 IST against UTC, and an expiry date of today).
- A job runs twice: nothing is doubled. A job runs while the module is at NV: it does nothing.
- A permission edit reaches every server within one refresh (5 s); an older snapshot never replaces a newer one.
- Token, password-reset, OTP and rate-limit windows at their exact expiry second.

### T10: Database migrations and the release upgrade
- Migrate a fresh database from V1 to V53 and check the schema matches JPA (`validate`).
- **Upgrade a copy of the production database** from cd5137c to the current build: V48 renumbering, V49-V53. Then check:
  - row counts before and after
  - every company code
  - logins still work
  - old documents still open
- Time the upgrade, and write down the way back: restore from the dump.
- This needs a `pg_dump` of production. The dump stays on this machine, encrypted, and is never committed.

### T11: Frontend, automated
- **Route check:** each of the 41 pages is opened as each role that can see it, and as a role that cannot. The page loads with no console error, or shows Access Denied; it never shows a blank screen.
- **Buttons match the server:** the buttons shown on every record equal the `allowedActions` the server returns.
- **Behaviour checks:**
  - deep links and page refresh on every route
  - the session ends in the middle of a form
  - a 409 from a double submit
  - empty states and paging
  - dd/mm/yyyy dates everywhere
  - widths of 1366 px and 390 px
- **Tooling** (see question 1): Playwright for a small set of critical-path flows plus the route check, or the same checks done by hand through Chrome.

### T12: Full walk in the browser, as real users would
- The pilot plan (RFQ to closure, 7 pages) with every role signed in as itself, on a fresh seeded database.
- The 45-step registration and suspension checklist (`docs/TEST_CHECKLIST_SLICES_0-6.html`).
- Every finding from the walk becomes a test before it is fixed.

### T13: Operations and resilience
- **Load:** re-run the k6 hot paths, adding the registration and suspension endpoints. Run the backend with production memory limits (1100 MB container, `-Xmx640m`), and also on the 1 GB Micro, to see where it breaks.
- **Dependencies down:** what happens when Redis, the database or SMTP is unavailable. Expect clear errors, no data half-written, and recovery once it is back.
- **Security again:** a ZAP scan signed in as a customer, a supplier and each ERGO role; Trivy on the images; npm audit.
- **Backup and restore drill:** dump → encrypt → restore into an empty database → the app starts and the data matches.
- **Email:** every notification email is rendered and sent through a test SMTP. Check links, names and that no hidden data appears.

## 4. Order and size

| Chunk | Mostly | Rough size |
|---|---|---|
| T0 | tooling and inventory | ½ sitting |
| T1 | auth sweep and flows | 1 sitting |
| T2 | role-sheet sweep | 1 sitting |
| T3 | company and ID sweep | 1-2 sittings |
| T4 | leak scanner | 1 sitting |
| T5 | workflow state machines | 2-3 sittings |
| T6 | input and files | 1-2 sittings |
| T7 | side effects and suspension | 1 sitting |
| T8 | concurrency | 1 sitting |
| T9 | time and jobs | ½ sitting |
| T10 | migrations and prod upgrade | 1 sitting (needs the prod dump) |
| T11 | frontend automated | 2 sittings |
| T12 | browser walk | 2 sittings (some steps by you) |
| T13 | operations and resilience | 1-2 sittings |

That's about 16-20 sittings. T1-T4 come first, because a leak or refused-action bug is the worst thing that can reach a real company. T10 must finish before the slice 7 release.

**Running it:**
- Each chunk runs only its own tests while it is being built (`-Dtest=...`), then one full verify at the end. The machine kills full runs when memory is low.
- The `qa-test-engineer` agent can write the adversarial tests per chunk. `security-reviewer` runs before every commit.

## 5. Questions before starting

1. **Frontend tooling.** Add **Playwright** as a dev-only dependency for the route check and about 5 critical-path flows (recommended: repeatable, and it catches regressions after this campaign)? Or keep the frontend checks manual in Chrome?
2. **Production dump for T10.** May I take a `pg_dump` of the production Neon database? It is also the backup that has been overdue since 24 Nov. It stays encrypted on this machine and is never committed.
3. **Fixing.** Critical and High fixed inside each chunk, Medium and Low batched at the end (recommended)? Or log everything first and fix afterwards?
4. **JaCoCo.** Add the coverage plugin to the backend build (test-only)?
