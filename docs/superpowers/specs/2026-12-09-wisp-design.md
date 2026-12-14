# Wisp design

Wisp is a long-running Java service on the home NUC that lets Claude Code work through GitHub issues on its own. It notices issues that are marked ready, implements each one in an isolated workspace, opens a PR, and keeps handling review feedback until the PR is merged or closed. Temporal does the orchestration, so long waits, retries and restarts are handled for you instead of by hand-rolled state.

This doc is the full design, built from `docs/design-notes.md` (the brainstorming snapshot) plus the decisions made after it.

## Why it exists

Both users already point Claude sessions at issues by hand, all day. Wisp automates that hand-off: mark an issue ready, walk away, come back to a PR. It's also an interesting architecture problem, which is part of why it's built on Temporal instead of a cron job and a database table.

The closest off-the-shelf option, `anthropics/claude-code-action`, covers issue -> PR -> review but can't trigger on GitHub Projects v2 status changes. The `mike` account's whole flow runs through a Projects board, so that's a deal-breaker. Claude runs on a Pro/Max **subscription** login, not API billing, since API billing for ~50 issues a month was estimated at $250-400.

## Goals, non-goals and anti-goals

The goals:

- **Two triggers, one workflow.** A card moved to "Ready for Claude" on the `mike` account's user-owned Project, or an issue labelled `claude:auto`, both start the same per-issue workflow.
- **One issue = one PR.** The agent starts cold with only the issue (body and comments) and the repo.
- **Respect dependencies.** An issue only starts once every native "blocked by" issue is closed.
- **Graceful hand-back.** When the agent can't finish, it explains on the issue and gives the issue back to a human. If it made changes, they go up as a **draft PR** titled `[In Progress] <issue title>` that's linked to the issue, so a human can see the work so far.
- **Review loop.** Review comments, review summaries, conversation comments and CI failures get batched, fixed, pushed and answered until the PR is merged or closed.
- **The agent takes no actions.** The agent only edits files and runs commands (build, tests) inside its workspace. Every action that leaves the workspace is a plain Java method that Temporal calls as an activity: committing, pushing, opening PRs, commenting, reacting, labelling and moving cards.
- **Live within the subscription.** Wisp watches the subscription's usage. At 90% it stops cleanly, pushes what it has, says where it left off, and picks the work back up on its own once the limit resets.
- **Isolation.** Each job gets its own workspace (milestone 1) and later its own container plus its own Docker Compose project (milestone 3).

The non-goals:

- Efforts that span several PRs. Those stay interactive.
- GitHub draft Project items. Wisp only works with real issues.
- Webhooks and a GitHub App in v1. Polling only - see the Constraints section.
- Kubernetes. Docker Compose on the NUC is plenty for two users.
- Auto-merging, resolving review threads, or editing GitHub Actions workflow files.

The anti-goals - things that would make Wisp a failure even if it technically works:

- **Leaking a secret** into a push, PR description or comment.
- **Touching production.** Only dev-grade secrets ever reach a job.
- **Surprise API bills.** Claude must run on the subscription login, never an API key.
- **Spam.** Repeating the same "waiting on #N" or hand-back comment every poll.
- **Taking orders from strangers.** Acting on feedback from someone without write access to the repo.

## Constraints

Here's what shapes the design, and why each one matters:

- **Polling, not webhooks.** Creating a GitHub org failed with "Access is temporarily restricted". Project webhooks are org-only, and GitHub Apps can't see user-owned Projects. So Wisp polls about every 2 minutes.
- **Personal accounts for now, a bot account later.** Wisp runs with two sets of credentials, one for the `mike` account and one for the `stacey` account. Each set is one GitHub token plus one Claude subscription login. Each account's repos run on that account's credentials, so the `stacey` account's issues use its own subscription's quota, not the `mike` account's. The token types differ:
  - The `mike` account uses a classic PAT with the `repo` and `project` scopes, since fine-grained tokens don't support user-owned Projects.
  - The `stacey` account's repos are org-owned, so it can use a fine-grained token scoped to just those repos, if the org allows it.
  - Both tokens deliberately have **no `workflow` scope**.

  Moving to a bot account later only changes config.
- **Wisp acts as you.** Because the credentials are personal, everything Wisp posts shows up under your own name. That has four consequences, and the design handles each one:
  - Wisp can't tell its own comments from yours by author. So every comment it posts carries a hidden marker (see the State on GitHub section).
  - Reactions can't tell the difference either. If you add 👀 by hand, it would look like Wisp's. So "handled" is tracked in workflow state, and reactions are just a visible signal for humans (see the Review loop section).
  - GitHub doesn't notify you about your own @-mentions. So notifications go out through **ntfy** instead (see the Notifications section).
  - You can't approve your own PRs. If the `stacey` account's org requires approvals, a teammate has to approve the PRs Wisp opens under that account.

  One important callout is the blast radius: the `mike` account's classic PAT on the NUC can reach every repo that account can. That's one more reason the agent never sees a GitHub token.
- **No Java Agent SDK.** Wisp shells out to the `claude` CLI, which is also what makes the subscription login work.
- **The NUC is small.** At most 2 agent runs at once, to protect the CPU and the subscription's usage limits.
- **SHA-256 repos.** The Wisp repo itself (https://github.com/mikeciav/wisp) uses SHA-256 object IDs, and target repos might too.
  - Important note: use the `git` CLI for everything git-related. Please don't use JGit, since its SHA-256 support is thin.
  - Never parse or store object IDs as 40-character strings.
- **The whole service is Java.** Kubernetes is optional and not needed.

## Approaches considered

Three ways to structure the service were on the table:

1. **One service (picked).** A single Spring Boot app is the Temporal worker for everything: polling, workflows, GitHub calls and the agent runs. Compose runs Temporal and Wisp. It has the fewest moving parts and is the easiest to reason about while learning Temporal. The cost is that restarting Wisp interrupts any agent run in progress. Temporal retries the run, but it starts over.
2. **Orchestrator and runner as separate deployables.** Workflows and GitHub calls live in one container. Agent runs live in another, which is the only one with the Docker socket and the Claude login. You can redeploy without killing runs, and the runner could move to another machine later. The cost is two deployables, shared contract types and more wiring than two users need on day one.
3. **No Temporal**, just a plain scheduler and a state table. This was ruled out: durable multi-day waits, debounce timers and retries are exactly what Temporal is for, and the architecture is part of the point.

**Approach 1** was chosen: one module, one deployable.

One important callout is how the concurrency cap works under approach 1. A Temporal worker's "max concurrent activities" setting applies to every activity on its task queue. Capping that queue at 2 would throttle GitHub calls along with agent runs. So the single Wisp process registers **two workers on two task queues**:

- `wisp` for workflows and GitHub activities.
- `wisp-agent` for the agent activity only, capped at 2 concurrent runs.

It's still one module and one deployable - it's just the cheapest correct way to enforce the cap.

## How it fits together

Docker Compose on the NUC runs three services:

- **`temporal`**: the Temporal dev server with SQLite persistence on a volume (`temporal server start-dev --db-filename /data/temporal.db --ip 0.0.0.0`). The Temporal UI comes built in. This is the smallest setup that survives restarts. If it ever creaks, the upgrade path is the Temporal server on Postgres, with no code changes.
- **`wisp`**: the Spring Boot app, built with the `temporal-spring-boot-starter`. It runs on the current Java LTS (25), and its package is `dev.mikeciav.wisp`.
- **`ntfy`**: a self-hosted ntfy server, which sends push notifications to the ntfy phone app. See the Notifications section.

Wisp's own image needs a few tools baked in:

- `git`
- Node and the `claude` CLI
- From milestone 3 on, the Docker CLI, used to talk to the host's Docker socket

It mounts three volumes:

- `/srv/wisp/repos` for bare mirror clones (a cache per repo)
- `/srv/wisp/work` for per-job worktrees
- `/srv/wisp/secrets` for the `nuc` secret source, read-only, from milestone 3 on

### Wisp's config

Wisp's own config lives in `application.yml`, plus env vars for secrets. It looks roughly like this:

```yaml
wisp:
  poll-interval: 2m
  accounts:                                  # one set of credentials per person
    mike:
      github-token-file: /run/secrets/mike_github_pat    # files, not env vars
      claude-token-file: /run/secrets/mike_claude_token  # from `claude setup-token`
      ntfy-topic: wisp-mike
      repos:                                 # allowlist - nothing outside it is touched
        - mikeciav/wisp
      project:                               # optional - only the `mike` account has a Project trigger
        owner: mikeciav                      # user-owned Project
        number: 1                            # the Project's number
        status-field: Status
        statuses:
          ready: "Ready for Claude"
          in-progress: "In progress"
          in-review: "In review"
          needs-human: "Needs human"
          done: "Done"
    stacey:
      github-token-file: /run/secrets/stacey_github_pat
      claude-token-file: /run/secrets/stacey_claude_token
      ntfy-topic: wisp-stacey
      repos:
        - some-org/team-app
  agent:
    max-concurrent: 2                        # across both accounts
    run-timeout: 90m
    heartbeat-timeout: 5m
    usage-pause-at: 0.90                     # pause at 90% of either usage window
    auto-resume: true                        # false = wait for a human re-trigger
  feedback:
    debounce: 5m
  retries:
    max-handbacks: 3
```

The `repos` allowlist matters more than it looks. Wisp lists labelled issues per repo, and only for repos on the list, so a stray `claude:auto` label elsewhere never matters. Wisp only considers issues in allowlisted repos that also have a `.wisp.yml` committed on their default branch.

The allowlist also decides whose credentials an issue runs on. A repo belongs to exactly one account, and every GitHub call and agent run for that repo's issues uses that account's token and Claude login. Note that a repo listed under both accounts is a config error, and Wisp refuses to start.

### Per-repo opt-in: `.wisp.yml`

Each repo opts in with a committed `.wisp.yml` (renamed from `.autoclaude.yml`). It holds no secret values, only secret names:

```yaml
image: eclipse-temurin:21          # milestone 3: the job container's image
compose: docker-compose.dev.yml    # milestone 3: services the job needs (DB, etc.)
setup: ./gradlew build -x test     # runs before the agent starts
secrets:                           # milestone 3
  source: railway                  # railway | nuc
  environment: dev                 # railway only - never production
  names: [DATABASE_URL, STRIPE_TEST_KEY]
```

In milestone 1, only `setup` is honored. A repo whose `.wisp.yml` asks for `secrets` or `compose` gets handed back with "this repo needs milestone 3 features", rather than running half-configured.

## Triggers and polling

A Temporal **Schedule** starts a short `PollWorkflow` every 2 minutes, with the overlap policy set to skip. That way polling shows up in the Temporal UI like everything else, and a slow poll never stacks up behind itself.

Each poll does five things:

1. **Finds Project candidates.** The REST Projects API (`GET /users/{owner}/projectsV2/{number}/items?fields=<status field>`) lists items on the `mike` account's Project whose Status is "Ready for Claude". Draft items and issues outside the allowlist are ignored.
2. **Finds label candidates.** For each allowlisted repo, `GET /repos/{owner}/{repo}/issues?labels=claude:auto&state=open` lists the open issues that carry the label. Pull requests in the response are skipped.
3. **Checks blockers.** For each candidate, it reads the native issue dependencies (`blocked_by`). If any blocker is still open, the issue is skipped this round. The first time that happens, the poll posts one "Waiting on #N" comment. It recognizes its own earlier comment by a hidden marker (see the State on GitHub section), so the comment is never repeated.
4. **Checks the retry cap.** See the When the agent can't finish section.
5. **Starts the workflow.** It starts `IssueWorkflow` with the ID `issue:<owner>/<repo>#<n>`, using the "allow duplicate" ID reuse policy. If a run is already going, the "already started" error is expected and ignored. That's how a re-found issue doesn't get a second run.

Note that a blocker closed as "not planned" counts as closed. The agent's prompt carries the content of every closed blocker, with a note on the ones closed as "not planned" so the agent knows the dependency never landed.

## The issue workflow

`IssueWorkflow` is one Temporal workflow per issue. It runs from claim to PR merge, which can take days. Here's each phase in more detail.

### 1. Claim

Wisp marks the issue as taken, so the next poll doesn't find it again:

- For a Project trigger, it moves the card to "In progress".
- For a label trigger, it swaps `claude:auto` for `claude:working`. Without the swap, an issue whose PR was closed unmerged would match the label query again and loop forever.

But what if an issue matches both triggers, say it's labelled `claude:auto` and also sits on the Project? Wisp updates **both signals** at every status change: the label swaps and the card moves. The workflow state records which signals the issue has (a set, not one trigger type), so neither one is left stale and re-found by the next poll. The same rule applies at every later status change - "In review", hand-back, merge and close.

It then re-checks blockers, since time may have passed. If a new blocker turned up between the poll and the claim, Wisp **un-claims**. It puts the card back in "Ready for Claude" and/or restores `claude:auto`, posts the one-time "Waiting on #N" comment, and ends the workflow. The next poll then treats the issue like any other blocked candidate. This doesn't count as a hand-back. It also reads `.wisp.yml` from the default branch. From milestone 3 on, it fails fast if any listed secret is missing, handing back with "missing `X`".

### 2. Prepare the workspace

Wisp creates or refreshes the bare mirror in `/srv/wisp/repos/<owner>/<repo>.git`. Then it adds a worktree in `/srv/wisp/work/<owner>/<repo>/<n>` on the branch `wisp/issue-<n>`. If that branch already exists on GitHub, the worktree continues from it. That's the case after a usage-limit pause (see the Usage limits section). Otherwise the branch is new, cut from the default branch. Finally it runs `setup` there, if `.wisp.yml` has one.

### 3. Run the agent

This is the `runAgent` activity, on the `wisp-agent` queue. It shells out to the CLI like this:

```bash
claude -p "<prompt>" \
  --output-format stream-json \
  --verbose \
  --dangerously-skip-permissions   # unattended - safe only because the job is isolated
```

The prompt includes:

- the issue title and body
- every comment on the issue **from someone with write access**, so a retry sees the whole conversation, including earlier hand-backs and human replies. Comments from anyone else are dropped, which extends the "taking orders from strangers" anti-goal to issues. The issue body is always included, even when a stranger wrote it, since whoever applied the trigger has endorsed it.
- each closed blocker's title, body and comments. Like the main issue, a blocker's title and body come from its author, who may not be a collaborator. Comments are kept only from people with write access to the blocker's repository. Wisp includes at most 10 closed blockers, the 10 most recent comments on each, with bodies cut to 10,000 characters and comments to 5,000. Any blocker closed as "not planned" gets a note. A blocker in a repository the account cannot read is listed without comments.
- when continuing after a pause, the "where I left off" comment, plus a note that the branch already holds work in progress
- an instruction not to commit, push or call GitHub, since Wisp does all of that
- the result contract below

The activity heartbeats on every stream-json event. It has a 90-minute start-to-close timeout, a 5-minute heartbeat timeout and **at most 2 attempts**. A second attempt covers a NUC reboot mid-run, and it starts from a fresh worktree.

**The agent takes no actions.** This is the core rule of the design. The agent can edit files in its worktree and run commands in its sandbox, which it needs to build and test its work. That's all it can do. It never commits, pushes or talks to GitHub, and it never sees a GitHub token. Every one of those actions is a plain Java method on an activity interface, which the workflow calls. Here are the activities:

- `GitActivities`: refresh the mirror, create the worktree, commit, push and delete branches. These shell out to the `git` CLI.
- `GitHubActivities`: read issues, PRs, comments, dependencies and permissions; open PRs; comment, reply and react; change labels; move Project cards.
- `AgentActivities`: run the agent, and write the pause summary. These are the only activities that start `claude`.
- `NotifyActivities`: send ntfy notifications.

So the workflow is the only place where decisions turn into actions. It's also the only place to read when you want to know what Wisp can do.

**The result contract.** The agent reports back through a file instead of acting. Wisp passes it a path outside the repo in the env var `WISP_RESULT`, and the agent writes a JSON file there before finishing:

```jsonc
{
  "status": "done",                 // done | blocked
  "summary": "What changed and why", // becomes the PR body
  "prTitle": "Add retry to the sync job",
  "commitMessage": "Add retry with backoff to SyncJob", // Wisp commits with this
  "handback": null,                  // when blocked: what was tried and what's in the way
  "responses": []                    // feedback runs only - see below
}
```

If the file is missing or invalid, that counts as a failed run. After a good run, Java commits whatever changed in the worktree with `commitMessage`, and then pushes. If the agent made commits anyway despite the instruction, they're simply pushed along with the rest.

But why keep the agent off GitHub entirely? Two big benefits. First, Wisp holds the only GitHub token, so a prompt-injected agent has nothing to leak it with. Second, every outgoing write passes through one place, which is exactly where the secret scan goes (see the Secrets section).

### Usage limits

Wisp runs on each person's Claude subscription, which has a 5-hour window and a 7-day window. Wisp watches both and stops at 90% of either. That way the last 10% is left for its own wrap-up and for whatever you're doing interactively.

**How Wisp sees usage.** With `--output-format stream-json`, the CLI emits `rate_limit_event` messages carrying live usage for each window. This was checked against CLI 2.1.341, and an event looks like this:

```json
{"type": "rate_limit_event",
 "rate_limit_info": {
   "status": "allowed",
   "unifiedWindows": {
     "five_hour": {"utilization": 0.14, "resetsAt": 1796884200, "status": "allowed"},
     "seven_day": {"utilization": 0.08, "resetsAt": 1797127200, "status": "allowed"}}}}
```

Important note: this event isn't documented, so pin the `claude` CLI version in Wisp's image. Upgrade it on purpose and re-check the format each time. How often the event fires during a long run hasn't been verified yet (see Open questions).

**Before a run.** Wisp remembers the most recent usage it saw for each account, along with `resetsAt`. If either window was last seen at 90% or more and hasn't reset yet, the run doesn't start. The workflow sleeps until `resetsAt` instead. Wisp can't see the usage you add interactively, though. So if it has no recent reading, it just starts. The first event arrives within the first response, and Wisp pauses right away if it's already over.

**Pausing a run.** As soon as an event shows 90% or more in either window, the `runAgent` activity stops `claude` (SIGINT, then SIGTERM after a grace period). It returns `PAUSED` with the session ID, the usage and `resetsAt`. The workflow then does six things:

1. **Summarizes.** A `summarizeProgress` activity resumes that Claude session (`claude --resume <session-id> -p ...`) for one short, tool-free turn: "summarize what you've done, what's left, and anything the next run should know". If that fails, Wisp falls back to a summary built from the run's own stream log - the files touched and the last few steps.
2. **Commits and pushes.** Java commits the worktree as `WIP: paused at usage limit` and pushes it to `wisp/issue-<n>`, after the secret scan. Before a PR exists, that's a plain branch with no PR yet. In the review loop, it's the PR's own branch.
3. **Comments.** Wisp posts the summary, a link to the branch, the usage and the time it expects to resume. Before a PR exists, the comment goes on the issue. In the review loop, it goes on the PR.
4. **Labels.** Wisp adds `claude:paused`. The card stays where it is.
5. **Notifies.** The account's ntfy topic gets a push notification.
6. **Waits.** With `auto-resume: true`, the workflow sleeps on a durable timer until `resetsAt` plus a couple of minutes. With `auto-resume: false`, the workflow ends and the issue waits for a human re-trigger.

**Resuming.** When the timer fires, Wisp re-reads the issue before doing anything:

- **If a human took over,** meaning `claude:paused` was removed, the card moved, or the issue or PR was closed, Wisp leaves everything alone and ends. The branch stays, since someone is clearly working with it.
- **Otherwise,** Wisp removes `claude:paused` and starts a **fresh** run on the existing branch. The prompt includes the pause summary and any comments added during the pause. Before a PR exists, this goes back to step 3 of the workflow. In the review loop, it re-runs the interrupted batch, and those comments still have their 👀.

A manual re-trigger with `auto-resume: false` follows the same path, through the poller and a new workflow run. That's why the workspace step continues from an existing branch.

But why a fresh run instead of resuming the Claude session itself? Session files live on local disk and can go missing, and a fresh run that reads the summary and the branch works the same either way. Pauses never count toward the hand-back cap. They have a cap of their own, though: a run that pauses six times in a row without finishing or getting stuck is handed back as an infra failure (`Paused 6 times in a row at the usage limit.`), with a link to the branch. Its work is still committed and pushed first. And when a pause carries no `resetsAt`, the wait is a guess that doubles with each pause: 30 minutes, then 1 hour, 2 hours, and at most 4 hours.

Note that if `claude` hits the hard limit anyway - say, you burned through the last 10% interactively - the run is treated exactly like a 90% pause. The summary step may fail in that case, so the stream-log fallback covers it.

**No API billing.** Wisp starts `claude` with a scrubbed environment, so the agent doesn't inherit anything by accident. It refuses to start if `ANTHROPIC_API_KEY` is set anywhere in its own environment, so a stray key can never silently switch the agent to API billing. The subscription login comes from `CLAUDE_CODE_OAUTH_TOKEN`, which each person generates once with `claude setup-token`. It's read from that account's `claude-token-file`.

**Isolating the agent in milestone 1.** Until per-job containers arrive, `claude` runs inside the Wisp container, so a little care keeps it away from Wisp's credentials:

- It runs as a separate unprivileged Unix user (`agent`, via `setpriv`), so it can't read `/proc/<wisp-pid>/environ`.
- It gets a scrubbed environment with just `PATH`, `HOME`, `CLAUDE_CODE_OAUTH_TOKEN` and `WISP_RESULT`.
- The GitHub tokens live in files only the `wisp` user can read, never in env vars.
- The agent's `HOME` is a per-account directory owned by `agent`, so the two people's Claude sessions never mix.

### 4. Open the PR, or hand back

- **`done`:** Wisp pushes the branch and opens a PR titled from `prTitle`. The body is the summary plus `Closes #<n>`. Wisp then moves the card to "In review" (Project trigger) or leaves the `claude:working` label in place (label trigger).
- **`blocked`:** see the When the agent can't finish section.
- **No commits but `done`:** Wisp treats this as `blocked`, with the handback "agent reported done but made no changes".

### 5. Review loop

Once the PR is open, the workflow loops: wait 2 minutes on a durable timer, then run a `fetchPrState` activity. Each round, that activity gathers feedback Wisp hasn't handled yet, from five places:

- inline review comments
- review summaries
- conversation comments on the PR
- review threads with new replies
- failed CI check runs on the PR's head commit

It applies four rules to that feedback:

- **"Handled" lives in workflow state.** The workflow keeps the set of comment and review IDs it has already handled. Anything not in that set is unhandled. Reactions can't be used for this, since Wisp reacts with your own account and your manual reactions would look identical. Reactions are still added, but only as a visible signal for humans.
- **Wisp's own comments are skipped.** It recognizes them by their hidden marker, not by author.
- **Only people with write access count.** Authors are checked through the collaborator permission endpoint, looking for `admin`, `maintain` or `write`. Results are cached for a day.
- **Debounce.** Wisp only acts once the newest unhandled item is at least 5 minutes old. That covers batched reviews and a local review agent that posts comments one at a time.
- **CI failures can't take reactions.** For those, "handled" means "Wisp already ran on this head commit after this failure". That's tracked in workflow state.

When a batch is ready, Wisp works through it in order:

1. **Claim.** It adds 👀 to every comment in the batch.
2. **Run the agent once.** The prompt contains the whole batch, plus failing CI logs (the tail of each failed job's log). The agent fills in `responses`, with one entry per comment: `{ "id": ..., "outcome": "fixed" | "reply", "text": ... }`.
3. **Push** the new commits. Wisp never force-pushes.
4. **Answer each comment.** A "fixed" comment gets a 👍. A "reply" comment gets the text as a reply plus 😕, and its thread stays open. Wisp never resolves threads.
5. **Record the batch as handled** in workflow state.

The loop ends when the PR is merged or closed:

- **Merged:** the card moves to "Done", the worktree, local branch and **remote branch** are removed, and the workflow completes. Deleting the remote branch keeps the repo tidy, and it lets a later re-run push a fresh `wisp/issue-<n>` without a force-push.
- **Closed without merging:** the same cleanup happens, and the card moves to "Done" as the notes say. For a label trigger, the `claude:working` label is removed so the issue doesn't sit there looking busy.

### When a review round fails

Once a PR is out of draft and in review, the normal hand-back (a new comment plus a draft) doesn't fit, so a failed review round **pauses** the loop instead. Note that the review loop only watches PRs that are ready for review. A hand-back draft waits for a human to re-trigger the issue. Pausing covers every kind of failure:

- the agent reports `blocked` on a request;
- the secret scan stops a push or reply;
- `setup` breaks;
- the run times out, or leaves no valid result file;
- the agent says "fixed" but made no commits.

Here's what Wisp does when a round fails:

1. It comments on the **PR** with what it couldn't do (or what broke), and sends an ntfy notification to the account's topic.
2. It moves the card to "Needs human" and/or adds `claude:needs-human`.
3. It marks the batch's comments as handled - the 👀 stays and the comment gets 😕 - so the same batch isn't retried forever.
4. It **keeps the workflow running** and keeps polling.

The next unhandled comment from someone with write access is picked up as a normal feedback batch, after the usual debounce. Picking it up moves the card back to "In review" and swaps `claude:needs-human` back to `claude:working`. A new CI failure on a new head commit resumes the loop the same way.

Note that the hand-back cap of 3 doesn't apply here. A PR can keep bouncing between Wisp and a human until someone merges or closes it.

A PR can sit in review for days, so the loop uses **continue-as-new** whenever Temporal suggests it (`Workflow.getInfo().isContinueAsNewSuggested()`). The workflow carries its small state forward: the PR number, the set of handled IDs, the handled-CI commit, the account and the trigger signals. This keeps the workflow history from growing without bound.

Note that handled IDs stay small. A PR collects tens of comments, not thousands. So carrying the set through continue-as-new is fine.

## When the agent can't finish

A hand-back has four parts:

- Wisp comments on the issue with what the agent tried and what's in its way, not just why it stopped.
- Wisp sends an ntfy notification to the account's topic, since GitHub won't notify you about a comment posted under your own name.
- For a label trigger, `claude:working` is swapped for `claude:needs-human`. For a Project trigger, the card moves to "Needs human".
- **If the agent made changes,** Wisp commits them, scans them, pushes `wisp/issue-<n>` and opens a **draft PR** titled `[In Progress] <issue title>`. The body is the hand-back text plus `Closes #<n>`, which links the PR in the issue's Development sidebar. The hand-back comment links the draft. If the agent made no changes, there's only the comment, since GitHub won't open a PR with no diff.
- The worktree is removed either way.

Why a draft? It can't be merged by accident and doesn't ask anyone for a review, and `[In Progress]` tells everyone at a glance that the work isn't done.

To retry, a human replies on the issue, then re-adds `claude:auto` or moves the card back to "Ready for Claude". The next poll starts a **fresh** `IssueWorkflow` run under the same ID. Temporal allows reusing an ID once the previous run has closed. The new run reads the whole comment thread, including the hand-back and the reply. If a draft PR exists, the run continues on its branch, so the agent starts from the work so far:

- **It finishes:** Wisp pushes to the same branch, replaces the title with the agent's PR title, updates the body, and marks the draft **ready for review**. It's the same PR, not a new one.
- **It gets stuck again:** Wisp pushes what's new, updates the draft's body, and posts a new hand-back comment.

Marking a draft ready is the one GitHub call that has no REST endpoint, so it uses a single GraphQL mutation (`markPullRequestReadyForReview`). See the What's left to the builder section.

**The retry cap is 3 hand-backs per issue.** Each hand-back comment carries a hidden marker, so the poller can count them straight from the issue. On a fourth trigger, Wisp posts one "hand-back limit reached" comment and returns the issue to needs-human without running the agent.

### When something other than the agent fails

Sometimes the run fails before the agent decides `done` or `blocked`. Here are some examples:

- the `setup` command fails;
- both attempts end with no result file, an invalid one, or the 90-minute timeout;
- git can't refresh the mirror;
- GitHub rejects the push.

Please don't let the workflow just fail in these cases, since the issue would sit in "In progress" (or `claude:working`) forever with nobody told. Instead, the workflow catches these failures at the top level and does a hand-back. The comment says what broke - the failing step plus the tail of its output - rather than what the agent tried. These hand-backs use a different marker (`<!-- wisp:infra-failure -->`) and **don't count toward the cap of 3**, since they aren't the agent's fault.

Note that the counter lives on the issue. That means a human who really wants another try can delete an old hand-back comment, which resets the count without any Wisp-side tooling.

### State on GitHub

Wisp keeps as much state as possible on GitHub, where both people can see it. The rest lives in workflow state. Every comment Wisp posts gets a hidden HTML marker on the first line. Since Wisp posts under your own name, the marker is the only way it can tell its comments from yours. Here's the format:

```html
<!-- wisp:handback attempt=2 -->
<!-- wisp:waiting-on blocker=owner/repo#41 -->
<!-- wisp:limit-reached -->
<!-- wisp:infra-failure -->
<!-- wisp:paused resets=2026-12-10T08:30:00Z -->
<!-- wisp:reply -->
```

The labels Wisp uses are `claude:auto` (the trigger), `claude:working`, `claude:needs-human` and `claude:paused`. Wisp creates any that are missing in a repo the first time it needs them.

## Notifications

Push notifications are deferred: milestone 1 logs each notification event instead of sending it, and the ntfy integration below lands after the core flow works end to end.

GitHub doesn't notify you about comments posted under your own account, so Wisp sends its own notifications through a self-hosted **ntfy** server in the Compose stack. Each account has a topic, and each person subscribes to theirs in the ntfy phone app. Wisp sends a notification for four events:

- a hand-back (with the issue link)
- a pause, and the resume that follows it
- a failed review round
- a newly opened PR

Note that ntfy is reached over the home network, or over Tailscale when you're away. Please don't expose it to the internet without auth enabled, since anyone could read the topics.

## Secrets (milestone 3)

Each job's secrets come from one of two sources:

- **`railway`**, for the `stacey` account's team project. Wisp uses a Railway token scoped to the **dev** environment only. Railway's token scoping still needs verifying.
- **`nuc`**, per-repo env files at `/srv/wisp/secrets/<owner>/<repo>.env`. The env files are filled in by hand over SSH, or a GitHub Actions workflow on a **self-hosted runner on the NUC** copies a `wisp` Environment's secrets into the file. That workflow has three guardrails:
  - It uses Environment-scoped secrets.
  - The runner runs as its own user, with write access only to the secrets directory.
  - Please don't let it run for fork PRs on public repos, since a fork could read the Environment's secrets.

Three rules apply whichever source a repo uses:

- **Fail fast.** Every listed secret must exist before the job starts. Otherwise Wisp hands back with "missing `X`".
- **Scan everything outgoing.** Before every push, PR body, comment and reply, Wisp scans the text and the pushed diff for known secret values. Anything with a match is blocked, and Wisp hands back instead. This scan exists from milestone 1, even though no secrets are loaded until milestone 3.
- **Dev-grade secrets only.** Wisp's jobs get their own dev credentials wherever the team uses per-person accounts (e.g. Neon). Docker Compose Postgres is preferred over a Neon dev database in the `stacey` account's project. The fallback is a Neon branch per job.

## Per-job containers (milestone 3)

Each job gets its own container from `.wisp.yml`'s `image`, with the worktree mounted into it, and `claude` runs inside. Wisp itself starts the repo's `compose` services as a per-job Compose project, with its own network, and tears them down when the job ends.

Wisp needs the host's Docker socket to do this. The agent never gets it.

Important note: the Docker socket is root-equivalent on the NUC. For a home server that's an accepted trade, but it's the main reason splitting into a separate runner deployable (approach 2) might be worth it at this point.

## Seeing what's running

For v1, the **Temporal UI is the status page**. Wisp registers three search attributes on `IssueWorkflow` - `WispRepo`, `WispIssue` and `WispPhase` - so you can filter to "everything in review" or "everything in `some-org/team-app`". A custom status page is a milestone 3 nice-to-have, not a requirement.

## Testing approach

Testing happens at three levels:

- **Unit-level.** Workflows are tested with Temporal's `TestWorkflowEnvironment` and time skipping. That makes the 5-minute debounce, the 2-minute loop and continue-as-new fast and deterministic.
- **Seams.** GitHub access sits behind a `GitHubGateway` interface, and agent runs behind an `AgentRunner` interface. The fakes keep in-memory issues and PRs, and they write canned result files.
- **End to end.** A throwaway sandbox repo plus a test Project on the `mike` account. A low `usage-pause-at` value (say 0.05) forces a pause, to exercise pause and resume for real. Each milestone is "done" when its flow works there for real.

## Milestones

The work comes in four milestones:

1. **Happy path.** Covers the poll via Schedule, both triggers, both accounts, the blocker check, claim, the workspace, the agent run, the Java commit, push and PR, "In review", hand-back with the retry cap, the usage-limit pause and auto-resume, ntfy notifications, the secret scan, the scrubbed agent environment and the Temporal UI search attributes.
2. **Feedback loop.** Covers handled-ID tracking, reactions, debounce, write-access checks, batched revisions, replies, CI failures, merge/close handling and continue-as-new.
3. **Hardening.** Covers per-job containers, per-job Compose projects, the `railway` and `nuc` secret providers and fail-fast secret checks, plus an optional status page.
4. **Later.** A bot account to replace the personal credentials. A GitHub App with webhooks for the `stacey` account's org repos, keeping a slow reconcile poll as the safety net.

## Open questions

These are known unknowns. None of them blocks starting milestone 1:

- **How often `rate_limit_event` fires.** Is it once per model response, or only when usage changes? Either way the design works, but a long tool call between events could carry a run a little past 90%. The 10% headroom absorbs that. The first milestone-1 runs should log every event to find out. A live run on 2026-12-13 emitted one `rate_limit_event` right after session start, before the first tool result, with the five_hour and seven_day utilization and reset times in `unifiedWindows`. How often it fires during a long run is still unmeasured.
- **Reactions on review summaries.** Do they work? Handled-tracking no longer depends on them, so the only question is whether the 👀/👍 signal shows up there. If it doesn't, Wisp replies with a short comment instead.
- **The `stacey` account's org token policy.** Does the org allow fine-grained tokens? If not, that account uses a classic PAT with `repo` scope.
- **Railway's token scoping.** Can a token really be limited to the dev environment?
- **Merge conflicts.** When the base branch moves on and the PR stops being mergeable, should Wisp ask the agent to rebase/merge? Left out of v1 - a human handles it.

## Left to the builder

The builder decides these:

- The Gradle vs Maven build, and the exact project layout inside the one module.
- How the REST client is structured internally. The API choice itself is decided: **GitHub REST only**, using the JDK's `HttpClient`. Projects v2 uses the `/users/{owner}/projectsV2/...` REST endpoints. **The one exception** is marking a draft PR ready for review, which only exists as the GraphQL mutation `markPullRequestReadyForReview`. It lives in a single gateway method and nothing else uses GraphQL.
- Exact retry and backoff policies for GitHub activities.
- How the prompt templates are worded and stored.
- The Compose file details, and how the `temporal` CLI is installed in its container.
