# Wisp: design notes (brainstorming in progress)

Snapshot of decisions from the initial brainstorming session (2026-12-09).
This is not the final design doc. **Next step:** lay out 2–3 build
approaches, pick one, then write the full design doc.

Items marked *(call)* are proposals Claude made that weren't explicitly
discussed. Push back on any of them.

## What it is

A long-running **Java service on the home NUC, orchestrated with Temporal**.
It lets Claude Code work through GitHub issues on its own:

- It finds work that's marked ready.
- It implements the work in an isolated environment and opens a PR.
- It handles review feedback until the PR is merged.

**Users:** Mike and his wife. It's small scale, with no need for
Kubernetes; Docker Compose on the NUC is enough.

**Why:** it automates what both of them already do by hand, which is
pointing a Claude session at an issue. It's also an architecture problem
Mike finds interesting.

**Name:** **Wisp**, after the Night Elf worker in Warcraft III.
- Bot account: `wisp-bot` or `<name>-wisp`
- Java package: `dev.<you>.wisp`
- Known name collisions, none in this domain: the Gleam web framework
  `wisp`, Square Misk's `wisp` Kotlin module, and the Wisp proxy protocol.

## Research summary (why build instead of buy)

- **`anthropics/claude-code-action`** covers issue→PR→review, but it can't
  trigger on GitHub Projects v2 status changes. **Not supporting Projects
  is a deal-breaker.**
- **Cost:**
  - GitHub runner minutes are negligible: about 2,250 min/month for 50
    issues, at $0.006/min, and free on self-hosted runners.
  - Claude API billing is the expensive part: an estimated $250–400/month
    for 50 issues on Opus 5.5.
  - **Fix: run `claude` on a Pro/Max subscription**, which adds no
    marginal cost but counts against usage limits.
- **Prior art worth looking at:** Baton, Fabrik and loope (Projects-board
  pollers), and OpenAI Symphony (issue tracker as the control plane).
  Cursor, Replit and Macroscope run their coding agents on Temporal.

## Triggers

Both triggers feed one issue-based workflow: `IssueWorkflow(owner/repo#N)`.
The trigger adapters sit in front of it.

- **Mike:** a story on his **user-owned** Project board moves to the
  Status **"Ready for Claude"**.
- **Wife:** while she works interactively, her agent files follow-up
  issues and labels them **`claude:auto`**.
- **Mechanism: polling every ~2 minutes.**
  - No GitHub App and no webhooks for now. Mike couldn't create an org
    ("Access is temporarily restricted"). Project webhooks are org-only,
    and Apps can't access user-owned Projects.
- **Always use real issues, not draft items.** PRs need an issue number
  to close, and discussion needs somewhere to live.
- **Future:** her repos are org-owned, so a GitHub App with webhooks is
  possible later for those repos only. A slow reconcile poll would stay
  as the safety net.

## Agent-written issues

Add an instruction to each person's `CLAUDE.md` that tells their agent
what an autonomous-ready issue contains:

- the goal
- relevant files
- acceptance criteria
- how to verify the change
- a native **"blocked by"** link if it depends on unmerged work, pointing
  at the **narrowest** issue, not the umbrella issue.

The service's agent starts cold, with only the issue and the repo.

**Scope:** one issue = one PR. Big efforts that span several PRs stay
interactive.

## Blocked issues

- Use GitHub's **native issue dependencies** (GA since Aug 2025, available
  over REST and `gh`).
- An issue is eligible when it's **triggered AND all blockers are
  closed**. Otherwise it's skipped and re-checked on the next poll.
- *(call)* If a blocker was closed as "not planned", treat the issue as
  unblocked, but mention it in the agent's prompt.
- *(call)* Post one "Waiting on #N" comment so it's clear why the issue
  hasn't been picked up. Don't repeat it.

## When the agent can't finish (option B)

- It **comments on the issue** explaining what's blocking it.
- It hands the issue back:
  - removes `claude:auto` and adds `claude:needs-human`, or
  - moves the card to a **"Needs human"** status.
- No PR and no leftover branch. The conversation stays on the issue.
- **Retry:** a human replies, then re-adds the label or moves the card
  back. The new run reads the whole comment thread.
- *(call)* The hand-back comment covers what it tried, not just why it
  stopped.
- *(call)* Each retry is a fresh workflow run under the same ID
  (Temporal allows reusing an ID once the previous run has closed).
- *(call)* Cap retries at 3, then stop.

## PR feedback loop

1. Each poll, gather PR feedback the **bot hasn't reacted to**:
   - inline review comments
   - conversation comments
   - review summaries
   - CI failures
2. **Debounce:** act only once the newest unhandled comment is about
   5 minutes old. This handles both batched reviews and a local review
   agent posting comments one at a time.
3. Claim the batch by adding 👀 to each comment.
4. Run the agent **once per batch** and push once.
5. Reply to each comment:
   - 👍 when fixed
   - a reply plus 😕 (or similar) for questions or pushback, leaving the
     thread open.
6. When the PR is merged or closed, the workflow ends and the card moves
   to Done.

*(calls)*
- "Unhandled" means no reaction **from the bot**; human reactions don't
  count.
- Only act on comments from **anyone with write access to the repo**,
  checked through the API.
- The bot never resolves review threads.
- To verify: whether reactions work on every comment type, review
  summaries in particular. If not, track those in Wisp's own state.

## Identity and auth

- A **machine user account** (one free per person under GitHub's terms),
  set up as a collaborator on Mike's repos and invited into his wife's
  org.
- A classic PAT with the `repo` and `project` scopes. Fine-grained tokens
  don't support user-owned Projects.
- **No `workflow` scope**, so the agent can't modify workflow files.
- Try adding the bot to Mike's user-owned Project (Settings → Manage
  access), so his personal token never needs to be on the NUC.

## Execution environment and secrets

- Each repo opts in with a committed **`.autoclaude.yml`** (rename to
  match Wisp). It contains **no secret values**:

  ```yaml
  image: eclipse-temurin:21
  compose: docker-compose.dev.yml
  setup: ./gradlew build -x test
  secrets:
    source: railway | nuc
    environment: dev          # railway only
    names: [DATABASE_URL, STRIPE_TEST_KEY]
  ```

- **Each job runs in its own container.** The **service** (not the agent)
  starts that repo's compose services as a per-job compose project and
  network. The agent never gets the Docker socket.
- **Secret sources:**
  - **`railway`**, for his wife's team project: the team already shares
    secrets in Railway. Use a token scoped to the **dev environment only,
    never production**.
  - **`nuc`**: per-repo env files on the NUC
    (`/srv/<wisp>/secrets/<owner>/<repo>.env`). Filled either by hand
    over SSH (Mike) or by Mike's idea, a GitHub Actions workflow running
    on a **self-hosted runner on the NUC** that copies an `autoclaude`
    Environment's secrets into the file. Guardrails for that workflow:
    - Environment-scoped secrets
    - The runner runs as its own user with write access only to the
      secrets directory
    - Watch out for fork PRs on public repos.
- **Fail fast:** check that every listed secret exists before starting.
  If one is missing, hand back with "missing `X`".
- **Scan outgoing text** (pushes, PR descriptions, comments) for known
  secret values, and block anything that contains one.
- **Dev-grade secrets only.** The bot gets its own credentials where the
  team uses per-person accounts (e.g. Neon).
- Mike would prefer his wife's project use Docker Compose Postgres
  instead of a Neon dev database. Fallback: create a Neon branch per job.

## Execution details (calls)

- The agent runs as a Temporal activity that shells out to
  `claude -p … --output-format stream-json` in a worktree or container.
  It heartbeats and has a timeout. There's no Java Agent SDK, and this
  approach uses the subscription login.
- Concurrency: 1–2 agent activities at a time, to protect the NUC's CPU
  and the subscription quota.
- Temporal runs as a dev server with persistence
  (`temporal server start-dev --db-filename …`) or as Docker Compose with
  Postgres.
- Possibly Spring Boot with the Temporal starter.

## Milestones (proposed)

1. **Happy path:** poll → claim → implement → open PR → move the card to
   "In review".
2. **Feedback loop:** reactions, debounce and revisions; CI failures.
3. **Hardening:** containers per job, secret providers, notifications,
   a status view.
4. **Later:** a GitHub App with webhooks for org repos.

## Still open

- Build approaches (next step)
- How to see what's running (status page? Temporal UI is enough?)
- Notifications
- Whether reactions are supported on review summaries
- Railway's token scoping (verify)
- Whether a bot can be added to a user-owned Project
