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

### BUG-1 · Reconnect recovery pass ignores pending permissions and forms · OPEN · MEDIUM · opened 2026-12-12
- **From:** code review of commit `326d97d` (SSE self-healing watchdog), 2026-12-12.
- **Problem:** `OpenCodeEventService.runRecoveryPass` only replays session
  *status* through `NotificationRouter.onRecoveredStatus`, so a permission
  request or form/question raised during a disconnect is never re-surfaced.
  With the new watchdog the dead window is bounded (~45 s read timeout +
  backoff + connect), but it is exactly the window the watchdog exists for:
  a permission asked while the phone was reconnecting stays invisible until
  the user opens the web UI.
- **Action:** widen the recovery pass: after reconnecting, fetch pending
  permissions and pending forms for active sessions (the v1 client already
  has `listPendingPermissions` for the car app; add the v2 equivalent) and
  feed them to `NotificationRouter` so missed "needs your input"
  notifications are posted (and their actions can reply). Add tests for the
  recovery mapping.

## Technical debt (DEBT)

## User experience (UX)

## Performance (PERF)

## Decisions (DEC)

## Operations (OPS)

## Compaction log
