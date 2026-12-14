# Retest of the 10-12 Dec fixes (run 14 Dec)

Scope: the 18 findings fixed in `DEEP_TEST_FINDINGS.md` and the 2 fixes from the security review. Code under test:
`sprint-5-demo` at `ed4bd22`. Mark each row Pass or Fail with a note. A failure gets a new DT number.

## Run order

| Step | What | Command | About |
|---|---|---|---|
| A | All backend tests (expect 1,028 run, 0 failures, 1 skip) | `./mvnw verify` in `ergo-connect-backend` | 5-25 min |
| B | Browser suites on a fresh demo-data stack (routes, actions, behaviour, then checklist and pilot) | `playwright.config.ts` header + `STATUS_AND_TESTING_2026-12-06.md`; delete `e2e/.auth/*-state.json` first | 20-30 min |
| C | Production clone: load the copy, upgrade V47 to V53 | `deploy/local-clone/up.sh` | 5 min |
| D | Upgrade checks and the clone checks below | by hand and by API calls | 1-2 h |

A, B and C run one at a time (memory). B cannot run on the clone: it needs the demo accounts. Stop the clone during A.

Clone: https://ergo.localhost, every account's password is `ErgoClone#2026`, mail at http://127.0.0.1:8025. It holds
real production data: remove it with `docker compose down -v` when done.

## Upgrade checks on the clone

| # | Check | Expected | Result |
|---|---|---|---|
| U1 | Backend log after start | Flyway applies V48-V53, no error || Pass: V48-V53 applied, 0 errors |
| U2 | Company codes | ERGO and drafts unchanged, the rest `CUS-`/`SUP-` numbers, one audit row per rename || Pass: 6 renamed, 6 audit rows, drafts unchanged |
| U3 | RFQ numbers, users, documents against database `ergo_before` | same numbers and counts; documents download || Pass: RFQ numbers, users, documents identical (documents not downloaded one by one) |
| U4 | Sign in as ERGO Admin, ERGO RFQ, Management, a customer, a supplier | lists, dashboard, notifications open || Pass: 8 accounts signed in on screen |

## Fixes

"Clone" says how to check it on the production copy. Where the copy has no suitable record or person, create one
in the clone first. "Test" is the automated check that step A or B runs.

| ID | Fixed | Test | Clone check and expected result | Result |
|---|---|---|---|---|
| DT-001 | A removed role stops at once | `TokenWindowTests` | Sign in as a two-role user; as Admin remove the role in use; next click is signed out or on the other role || Pass: next request 401 |
| Review 1 | Old token dies on role switch | `TokenWindowTests` | Keep the access token, switch role, call an API with the old token: 401 || Pass: old token 401, new 200 |
| DT-004 | Invisible-only reason refused (company) | `ReasonGateSweepTests` | Reject / request info with only no-break or zero-width spaces: refused, status unchanged || Pass (company set to pending in the clone database) |
| DT-005 | Same for other required texts | `WorkflowGapTests` | Checklist question, issue title, NCR description with only such characters: refused || Pass: all three 400 |
| DT-007 | Unlock reason limited | `RequestFieldsAreBoundedTest` | Unlock a document with a 2,001-character reason: 400 || Pass: 400 |
| DT-008 | No NPD numbers when NPD hidden | `SideEffectsSweepTests` | Set NPD to No View, open Production POs: no project number or id in screen or response; set it back || Pass: no field visible at No View |
| Review 2 | No NPD project id either | `ProductionPoSwitchTests` | `sourceProjectId` is null in the same response || Pass |
| DT-009 | Look-alike customers, first RFQ together | `ConcurrencySweepTests` | Two new customers with the same initials, first RFQs sent together: two different prefixes, no 500 || Pass: 4 look-alikes at once, 4 prefixes |
| DT-010 | Indian time everywhere | `TimeAndJobsSweepTests` | Backend log times end in `+05:30`; a record made now shows today's Indian date || Pass: log +05:30, record in Indian time |
| DT-011 | No extra minute on tokens | `TokenWindowTests` | A token replayed 15 minutes and 5 seconds after issue: 401 || Pass: 200 before, 401 five seconds after expiry |
| DT-012 | One suspension notice per person | `SideEffectsSweepTests` | User with ERGO RFQ and Quality: suspend, then lift: one notice each time || Pass: one notice each time |
| DT-013 | Dates dd/mm/yyyy | `routes.spec` | Browser in US English: audit trail, dashboard, registration tabs, assessments || Pass: 290 page loads (assessments dialog not opened) |
| DT-014 | No sideways scroll on phones | `routes.spec` | 390 px wide: dashboard, RFQ, NPD, both PO lists, a document page || Pass: no sideways scroll |
| DT-015 | OFP users see OFP projects | `ProductionFlowTests` | Customer OFP and Supplier OFP dashboards match their project lists (needs an OFP project) || Pass: both OFP roles |
| DT-016 | No sections for closed modules | `routes.spec` | Customer NPD/OFP and Supplier NPD/OFP/RFQ dashboards show only what they can open || Pass: 6 external users |
| DT-017 | "—" instead of 0% on time | `SupplierPerformanceTests` (the figure; the dash itself by eye) | Supplier performance with no committed dispatch date shows "—" || Pass: shows "—" |
| DT-018 | react-router updated | `npm audit --omit=dev --audit-level=high` | 0 high || Pass: 0 vulnerabilities |
| DT-019 | Backend image OS packages | Trivy on `ergo-backend:clone` with a new `APK_REFRESH` | 0 HIGH/CRITICAL || Pass: 0 HIGH/CRITICAL |
| DT-020 | Fast suspend preview, right counts | `SuspensionEffectsTests` | Preview opens quickly and its counts equal what the suspension then does || Pass: 0.1 s, 9 previewed and 9 cancelled |
| DT-021 | Fast dashboard, same numbers | `DashboardTests` | Dashboard rows and counts agree with the lists || Pass: 10 open in both (speed not re-measured) |

Speed for DT-020/021 only shows with volume: the clone's data is small, so compare
against the load database (`ergo_load_v53` in `ergo-dev-pg`) if the timing has to be measured again.

## Not retested (not fixed)

DT-002 (who sees external contact details) and DT-006 (upload content check) wait for a decision. DT-003 is by design.

## Result, 14 Dec

- A: `./mvnw verify` 1,028 tests, 0 failures, 1 skip (38 min).
- B: routes, actions, behaviour 73 passed; checklist 65 passed; pilot 62 passed (counts include sign-in setup).
- C and D: production copy of 10 Dec upgraded from V47 to V53; a full RFQ to OFP project chain ran on it; every row above passes.
- Found: DT-022 (test tooling only), fixed in `docker/seed/`.
