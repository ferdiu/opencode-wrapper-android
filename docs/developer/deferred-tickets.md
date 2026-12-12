# Deferred tickets
A running list of issues and improvements found during development or reported
by code/security reviews, intentionally **not** addressed where they were
found. Tickets can also be opened on user request ("keep this in mind,
address later"). Each entry records provenance, severity, and status.
- Status: `OPEN` · `IN PROGRESS` · `DONE` · `WONTFIX`
- Severity:
  - `BLOCKER` — must be fixed before the affected feature ships
  - `HIGH` — real bug or security exposure, schedule soon
  - `MEDIUM` — should be fixed, no urgency
  - `NIT` — polish, hygiene, minor debt

## Counters
| Type | Meaning                              | Next ID |
|------|--------------------------------------|---------|
| SEC  | Security finding                     | SEC-1   |
| BUG  | Confirmed defect                     | BUG-2   |
| DEBT | Technical debt / code quality        | DEBT-1  |
| UX   | User-facing behavior / usability     | UX-1    |
| PERF | Performance concern                  | PERF-1  |
| DEC  | Open design question (needs a human) | DEC-1   |
| OPS  | Deployment / operations / migration  | OPS-1   |

## Conventions
- Heading: `### <TYPE>-<n> · <short title> · STATUS · SEVERITY · opened YYYY-MM-DD`
- Body: `**From:**` provenance (review/user, branch, commit, date),
  `**Problem:**`, `**Action:**`, dated `**YYYY-MM-DD note:**` updates,
  `**Resolved:**` when DONE.
- New tickets go under their type section (create the section if missing).
- IDs are never reused; counters survive compaction.
- DONE/WONTFIX tickets are removed only by compaction, never edited away.

## Compaction config
- Trigger: user request, OR automatically when this file exceeds **400 lines**
- Rule: remove `DONE`/`WONTFIX` tickets resolved more than **90 days** ago
- Never remove: OPEN/IN PROGRESS tickets, this header, the counters table
- Log each compaction in `## Compaction log` (date, tickets removed, lines before/after)

## Security (SEC)

## Bugs (BUG)

## Technical debt (DEBT)

## User experience (UX)

## Performance (PERF)

## Decisions (DEC)

## Operations (OPS)

## Compaction log
- 2026-12-12 — compaction on user request (file was far below the 400-line
  trigger, and the removed ticket was resolved the same day, so the 90-day
  rule would normally have kept it): removed **BUG-1** (reconnect recovery
  ignored pending permissions/forms). Fixed in `5bfc5be` — the recovery pass
  now re-surfaces pending permissions and questions/forms for active sessions
  on both protocol generations, and `NotificationRouter` only alerts for
  newly seen requests so repeated recovery passes cannot re-alert. Lines:
  69 before → 61 after.
