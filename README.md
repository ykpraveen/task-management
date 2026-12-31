# Task Management (local demo)

Employees create tasks, assign them to a colleague, track status and deadlines, discuss them
with comments and files, and get in-app notifications, with optional captured email.
Tasks are private to their creator and current assignee.

This is a **local development and demo environment only**. Production deployment, public
exposure, high availability and real email are out of scope (see [Limitations](#limitations)).

| Part | Technology | Location |
|------|------------|----------|
| Identity, storage and live hints | Supabase (Auth, PostgreSQL, Storage, Realtime), pinned images | `infra/supabase/` |
| Edge and single-page app | nginx + React/TypeScript | `infra/edge/`, `apps/web/` |
| API gateway | Spring Cloud Gateway | `services/gateway/` |
| Task service (tasks, comments, files, history, reminders) | Spring Boot | `services/task-api/` |
| Notification service (inbox, Broadcast hints, email) | Spring Boot | `services/notifications/` |
| Identity tools (demo users, reconciliation) | Java CLI | `tools/identity/` |

Design documents: [spec](specs/001-task-delegation/spec.md),
[plan](specs/001-task-delegation/plan.md),
[quickstart validation guide](specs/001-task-delegation/quickstart.md),
[contracts](specs/001-task-delegation/contracts/).

## Prerequisites

You only need a working Docker daemon and Docker Compose v2 that can run Linux containers.
You don't need Java, Node or PowerShell on the host, because setup, migrations, tests and
scans all run in Compose tools containers.

| Host | Supported engine |
|------|------------------|
| Linux | Native Docker Engine with the Compose v2 plugin |
| macOS (Apple Silicon or Intel) | Docker Desktop, or a compatible engine such as Colima or OrbStack. All images are multi-arch (`linux/amd64`, `linux/arm64`) |
| Windows | Docker Desktop with the WSL 2 backend, or as a fallback a Docker Engine running inside a WSL distribution |

Plan for 16 GB of free RAM, four CPU cores and 80 GB of disk for the complete stack.

Check that the daemon works, not just that the `docker` command exists:

```sh
docker info
docker compose version
```

**Windows WSL fallback.** If either command fails in PowerShell, check whether a WSL
distribution already has a working daemon:

```powershell
wsl --status
wsl --list --verbose
wsl --distribution <name> -- docker info
wsl --distribution <name> -- docker compose version
```

If one works, run every following command inside that distribution (`wsl --distribution
<name>`) from its own checkout of this repository. Don't install or reconfigure Docker or WSL
just to run the demo. If neither environment works, note the exact error: container
validation is then blocked, not passed.

## Setup

Run these commands from the repository root.

```sh
cp -n .env.example .env
docker compose --profile tools run --rm setup
docker compose config --quiet
```

PowerShell:

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env }
docker compose --profile tools run --rm setup
docker compose config --quiet
```

`setup` fills each `__GENERATE__` placeholder in the ignored `.env` with a fresh random
secret and generates the Supabase ES256 signing keys. It never overwrites existing values, so
you can safely re-run it against existing credentials and volumes. It never prints secret
values either. `.env.example` holds placeholders only. Never commit `.env`.

Choose a local password for the synthetic demo accounts (at least 12 characters) and add it to
`.env` yourself:

```sh
DEMO_PASSWORD=<your local demo password>
```

## Start

```sh
docker compose up --build --wait
docker compose --profile tools run --rm demo-users
docker compose --profile tools run --rm identity-reconcile --check
docker compose ps
curl --fail http://localhost:8080/healthz
```

PowerShell: the same commands, but use `curl.exe` instead of `curl`.

`up --wait` starts the stack in dependency order and returns once every service is healthy:

1. Supabase (PostgreSQL, Auth, Storage, Realtime, internal API gateway).
2. `db-bootstrap`: a privileged one-shot job that creates schemas, roles, grants, identity
   triggers and the Realtime receive-only policies.
3. `task-api-migrate` and `notifications-migrate`: Flyway migrations using each service's
   owner role.
4. Runtime services (`task-api`, `notifications`, `gateway`) using non-owner roles that
   cannot run DDL.
5. `web`: the edge, the only service bound to a host port.

If a one-shot job fails, it blocks the services that depend on it, and `up` exits with an
error. Run `docker compose logs <job>` to see why.

`demo-users` idempotently creates four synthetic accounts, all with your `DEMO_PASSWORD`:

| Role in the demo | Email | Name |
|------------------|-------|------|
| Creator | `creator@demo.invalid` | Casey Creator |
| Assignee | `assignee@demo.invalid` | Avery Assignee |
| Replacement assignee | `replacement@demo.invalid` | Riley Replacement |
| Uninvolved user | `outsider@demo.invalid` | Oakley Outsider |

`identity-reconcile --check` must report zero drift between Auth accounts and the directory.

### Health

| Check | What it tells you |
|-------|-------------------|
| `curl --fail http://localhost:8080/healthz` | Aggregate status only: `{"status":"UP"}`, or a non-2xx response |
| `docker compose ps` | Per-container health. Jobs show `Exited (0)` when they succeeded |
| `docker compose logs <service>` | Structured logs. Credentials, query strings and task content are never logged |

Detailed health and metrics stay on Compose-internal ports. `task-api`, the gateway and the
edge are required. Notifications, Realtime and email are optional: if they are down, task
operations keep working, and the inbox either shows a visible error or falls back to polling.

### Ports

Every published port binds `127.0.0.1` only.

| URL | Service | When |
|-----|---------|------|
| http://localhost:8080 | The application (`EDGE_HTTP_PORT`) | Always |
| http://localhost:54323 | Supabase Studio (`STUDIO_PORT`) | `--profile admin` |
| http://localhost:54324 | Email capture UI (`EMAIL_CAPTURE_UI_PORT`) | `--profile email-capture` |

## Demo flows

Open http://localhost:8080 and sign in with the demo accounts. Use two browser windows,
one normal and one private, to act as two people at once. The
[quickstart](specs/001-task-delegation/quickstart.md#end-to-end-scenarios) lists the full
acceptance scenarios. The main flows are:

1. **Delegate.** As the creator, search the assignee by name or email. Create a task with a
   description and priority, then add a comment and a file. The assignee sees everything. The
   outsider can neither find the task nor reuse a copied attachment URL.
2. **Progress.** Set a deadline, then move the task through *In progress* and *Blocked* (a
   reason is required). As the assignee, request a new date. As the creator, approve it, then
   mark the task *Done*. The history records every change. Only the creator can cancel a task,
   and only the creator can reopen a cancelled one.
3. **Stay informed.** With both windows open, changes appear within 15 seconds without
   overwriting what you are typing. The inbox badge updates after a generic private hint.
4. **Reassign.** Reassign the task to the replacement user, who sees its full history. The
   former assignee loses access on their next request, and their copied download links stop
   working.
5. **Personalize.** Filter, sort and search your list, then hide or reorder columns with the
   keyboard. Column preferences are stored in this browser only.
6. **Profile.** Change your display name or time zone. Deadlines you enter as a date only
   afterwards resolve to 23:59 in the new zone.

Every workflow works with the keyboard and a screen reader. See
[contracts/ui-accessibility.md](specs/001-task-delegation/contracts/ui-accessibility.md).

## Email capture

Email is **disabled by default**, and there is no real-email mode. To try it, start the
capture SMTP server, then enable capture:

```sh
docker compose --profile email-capture up --build --wait
docker compose --profile tools run --rm delivery-policy email enable-capture --actor <your-name>
docker compose --profile tools run --rm delivery-policy email status
```

Only events that happen after you enable capture are delivered, and only to the capture
inbox at http://localhost:54324, which never relays to real recipients. Messages are generic
and never contain task text. To turn email off again and suppress pending sends:

```sh
docker compose --profile tools run --rm delivery-policy email disable --actor <your-name>
```

The service records each change with the actor and the time. Repeating a change has no effect.

## Safe restart and persistence

Ordinary restarts and recreation keep users, tasks, history, files and read states. Those live
in named volumes.

```sh
docker compose restart <service>      # restart one service
docker compose stop notifications     # task operations keep working; inbox work catches up later
docker compose start notifications
docker compose down                   # stops and removes containers, keeps volumes
docker compose up --wait
```

> **Warning:** `docker compose down --volumes` (or `-v`) and `docker volume rm` **permanently
> delete all demo data**. Never use them as a routine fix. Only reset when you explicitly mean
> to start over.

Updating to a new revision: `git pull`, then run `docker compose --profile tools run --rm setup`
(it adds any new secrets and keeps existing ones), then `docker compose up --build --wait`. New
migrations are applied automatically, and existing data is kept.

## Tests and security checks

Everything runs in containers. The `test` profile needs the stack running, except `test-unit`.

```sh
docker compose --profile test run --rm test-unit          # TypeScript typecheck, Vitest + axe, all JUnit suites
docker compose --profile test run --rm test-contract      # HTTP, Realtime and event contracts against the stack
docker compose --profile test run --rm test-e2e           # Playwright with axe in Chromium, Firefox and WebKit
docker compose --profile test run --rm test-performance   # k6: 50 concurrent users, p95 <= 2 s
docker compose --profile tools run --rm check-migrations  # migration ordering and immutability

docker compose --profile security run --rm scan-secrets
docker compose --profile security run --rm scan-source
docker compose --profile security run --rm scan-dependencies
docker compose --profile security run --rm scan-images
docker compose --profile tools run --rm release-gate
```

`test-contract` and `test-e2e` open many sessions from one address and account within minutes,
which the gateway's production limits (10 new Realtime connections and 120 API requests per
minute) would refuse with 429. Raise the limits for the test run only, then restore them:

```sh
REALTIME_CONNECTIONS_PER_MINUTE=120 API_REQUESTS_PER_MINUTE=600 docker compose up -d --wait gateway
docker compose --profile test run --rm test-contract
docker compose --profile test run --rm test-e2e
docker compose up -d --wait gateway   # back to the defaults
```

`test-performance` runs at the default limits: each simulated employee has their own account.
It seeds its 50 users and 1,000 tasks each (idempotently), and writes a summary to
`reports/performance/summary.json`. Playwright reports go to `reports/contract/` and `reports/e2e/`.

`test-unit` mounts the Docker socket so that Testcontainers can start PostgreSQL for the Spring
integration suites. Scanners write reports to the ignored `reports/security/` directory.
Findings are triaged in [docs/security/findings-register.md](docs/security/findings-register.md),
and the threat model is in [docs/security/threat-review.md](docs/security/threat-review.md).
`release-gate` fails if a scan is missing or failed, if the register is stale, or if a High or
Critical finding is unresolved and has no unexpired exception. A failed or unavailable scanner
counts as an incomplete check, never as a clean result.

## Limitations

- **Local demo only.** Plain HTTP on `localhost`, no TLS termination, no public exposure, no
  high availability and no production backup or recovery.
- **No real email.** Email is either disabled or captured locally. Choosing a real provider is
  a separate decision.
- **Demo scale.** The demo is sized for up to 50 simultaneous users, each with up to 1,000
  accessible tasks. PostgreSQL replaces a message broker only at this scale.
- **Live hints are best-effort.** Realtime hints carry no task data and grant no access. An
  existing subscription may keep receiving generic hints briefly after access changes. Every
  data request still rechecks access, and the inbox also polls.
- **Revocation is not remote erasure.** Losing access takes effect on the next request.
  Content already on screen clears on refresh or on a denied action, and files someone already
  downloaded cannot be recalled.
- **Out of scope for this release:** projects, subtasks, boards, completion approvals,
  recurring tasks, dependencies, time tracking, reporting, push notifications, external
  collaborators, multiple workspaces, offline editing, permanent task deletion and editing or
  deleting comments and attachments.
- **Synthetic data only.** Don't load real personal data or real files into the demo.
