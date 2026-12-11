# Status and hand-testing notes, 6 Dec 2026

## Where we are
- Branch `sprint-5-demo`, last commit `eb1e613`, pushed to `origin` and `mine`.
- Registration and suspension plan (`docs/REGISTRATION_AND_SUSPENSION_PLAN.md`): slices 0-6 and the slice 7 prep are built, committed and pushed. Last full test run: 971 tests, 0 failures, 1 deliberate skip.
- Left: the **slice 7 release**. It needs the production database fix and an explicit go. V48 renumbers company codes and cannot be undone; read the plan's release notes first.
- **Production** (old build `cd5137c`) is up again since the Neon quota reset on 1 Dec (checked 6 Dec). Nothing changed, so it will run out again around **17-20 Dec**.

## Waiting on a decision
1. How to fix the production database. Recommended: upgrade Neon to Launch (about $19/month, works at once) and cut the app's database checks while idle. Other options: wait for another outage, or move to Supabase free.
2. Take a backup now. The last good one is from 24 Nov.
3. Go for the slice 7 release.
4. Suspending a customer also cancels its own draft RFQs. Keep that?
5. Hosting quotations (Rs 17,000 for 4 months; Rs 6,550/month long term on AWS): labour prices blank, not sent.

## Hand-testing slices 0-6
- Checklist: `docs/TEST_CHECKLIST_SLICES_0-6.html` (45 tests). Open it in a browser and mark Pass / Fail / Skip with a note. Results are kept in that browser; **Copy results** gives a text summary to paste to Claude.
- App: http://localhost:5173. Every demo account's password is `ErgoDev#2026`.
- Do the sections in order: section 6 cancels RFQs and cannot be undone in the app.
- Not testable by clicking (covered by the automated tests): V48 renumbering (on a fresh database the old demo companies keep codes like ACME-AUTO; check it on a copy of the production data before release), two people acting at once, huge numbers such as 1E+2147483647 sent straight to the API.
- `management@acme.dev` cannot sign in ("No active role is assigned"). It's an older demo account, unrelated to these slices.

## Starting the test system (or resetting the data)
Needs Docker Desktop running and about 4-5 GB of free memory. Each backend start gives a fresh, empty database.

```bash
# 1. backend (from ergo-connect-backend/)
ERGO_CLAMAV_ENABLED=false JAVA_HOME="C:/Program Files/Java/jdk-21.0.10" ./mvnw spring-boot:test-run
# 2. frontend (from ergo-connect-frontend/)
npm run dev
# 3. demo data (from ergo-connect-backend/, once the backend answers on :8080)
C=$(docker ps --filter ancestor=postgres:17-alpine --format "{{.Names}}" | head -1)
docker exec -i $C psql -U test -d test -q < docker/seed/00-sessions.sql
node docker/seed-demo-data.mjs --only=1
docker exec -i $C psql -U test -d test -q < docker/seed/01b-after-phase1.sql
node docker/seed-demo-data.mjs          # must end with "0 skipped steps"
```

Stopping the shell can leave java on port 8080 and node on 5173 running: find them with `netstat -ano | findstr ":8080 :5173"` and end those process ids.

## Seed facts the checklist relies on
- Suspending Precision Castings: 1 quotation withdrawn (AA-2026-007, on hold) and 4 supplier quotes taken back.
- Suspending Bharat Motors: 4 RFQs cancelled (BM-2026-001 to -004); -005 (declined) and -006 (approved) are unchanged.
- Deccan Machining (SUP-00001) starts suspended. Vindhya Tools (SUP-00002) is pending approval, registered by `rfq@ergo.dev`.
- `admin@ergo.dev` registered Sahyadri Motors (CUS-00001) and Deccan, so it sees their Financial tab. Management sees every Financial tab.
