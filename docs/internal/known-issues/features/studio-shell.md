---
title: Studio shell known issues
contract: ../../features/studio-shell.md
updated: 2026-12-02
verified_at: 94bb994
---

# Studio shell known issues

Studio v2 phase 1 built the route table, the sidebar, the top bar, the palette, and the page states. Studio v3 added the account and settings pages, the Monitoring and Tracking setup entries, and the breadcrumb.

| Id | Severity | Issue | Breaks |
|---|---|---|---|
| SHL-KI-02 | Minor | The account menu cannot show the viewer's name, because no table stores it | SHL-FR-06, SHL-FR-19 |
| SHL-KI-04 | Minor | The sidebar still lists Dropped data, which the v3 entry list does not have | SHL-FR-05 |

## SHL-KI-02. The account menu cannot show the viewer's name, because no table stores it

- **Symptom.** The approved Shell board shows the viewer's name and role in the account menu, such as "Minh · Admin". Studio knows only the email and the role.
- **Cause.** `system_users` has `email` and `role` but no name, and sign-in reads no `name` claim from the ID token. The session cookie carries no name either.
- **Evidence.** Read from `infra/db/schema.sql` and `studio/src/widgets/v2-shell/ui/TopBar.tsx`, which takes `email` and `role` only.
- **Fix direction.** Store the token's `name` claim on `system_users` at sign-in, through a migration, and fall back to the email when the provider sends none. The admin authentication contract then names the claim.
- **Fixed by.** Not yet planned.

## SHL-KI-04. The sidebar still lists Dropped data

- **Symptom.** An admin's sidebar lists Dropped data under DATA, between the v3 entries. The contract's list has Monitoring and Tracking setup and no Dropped data.
- **Cause.** The route table in `studio/src/widgets/v2-shell/model/routes.ts` keeps the `dead-letters` entry (line 70) in section `data`, and `navFor` puts every reachable entry of a section in the sidebar. The page itself redirects to Monitoring (`studio/app/v2/data/dead-letters/page.tsx`, line 49).
- **Evidence.** Read from the code at `94bb994`.
- **Fix direction.** Move the `dead-letters` entry out of the sidebar's sections, keeping the route for its redirect.
- **Fixed by.** Not yet planned.
