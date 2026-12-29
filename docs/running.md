# Running Wisp with Docker Compose

This is how to run Wisp on a machine you own, such as the NUC or a Mac with Docker Desktop. `compose.yaml` starts three services: `temporal`, a dev-mode Temporal server that keeps its database on disk; `ntfy`, a self-hosted push-notification server; and `wisp`, which polls GitHub and runs Claude Code on the issues it finds. For the Fly.io test deployment, see [deploy-fly.md](deploy-fly.md) instead.

Everything Wisp keeps lives under one folder, `WISP_ROOT`. It defaults to `/srv/wisp`, which is what the NUC uses. On a Mac, point it at a git-ignored folder inside the repo:

```bash
export WISP_ROOT=$PWD/.wisp-local    # Mac only - leave it unset on the NUC
```

Important note: on a Mac, bind-mounted folders don't keep Linux file owners. Inside the container, files the agent writes show up as owned by root, and Wisp refuses a result file the agent doesn't own, so every run fails with "Result file is owned by root, not the agent". `compose.mac.yaml` fixes that by keeping `repos`, `work`, `runs` and `agent-homes` in Docker volumes inside the VM, where owners are real. The credentials, config and Temporal database still come from `WISP_ROOT`. On a Mac, add `-f compose.yaml -f compose.mac.yaml` to every `docker compose` command below.

## 1. Creating the token files

Wisp reads every token from a file, never from an env var. Each account needs two:

- **A GitHub token**, aka a classic personal access token, with the `repo` and `project` scopes. Please don't tick `workflow`, since Wisp should never be able to edit Actions files.
- **A Claude token** from `claude setup-token`, run once by each person on their own machine and logged in as themselves. It's tied to that person's subscription, which is how usage is counted per person.

Create the credentials folder and write each token into its own file. Run this once per file, and paste the token when it prompts:

```bash
mkdir -p "${WISP_ROOT:-/srv/wisp}/credentials"
cd "${WISP_ROOT:-/srv/wisp}/credentials"
read -rs -p "token: " T && printf '%s' "$T" > mike_github_pat; unset T    # then mike_claude_token, stacey_github_pat, stacey_claude_token
chmod 600 *
sudo chown root:root *    # Linux only - skip on a Mac, which has no root group
```

Important note: the files must belong to `root:root`, mode `600`. Wisp runs as root inside the container, so it can still read them. The agent runs as uid 1001, which can match a real user on the host, so a token file owned by that uid would be readable by that user. The credentials folder itself can stay as it is (`mkdir` gives it your ownership and `755`), since only the files hold secrets.

Note that `read -s` keeps the token out of your terminal and your shell history, and `printf` is a shell builtin, so it never shows up in the process list either. Don't put these files in the repo.

## 2. Creating the folders

Wisp needs four folders next to `credentials`, plus one each for Temporal's database and ntfy's message cache:

```bash
mkdir -p "${WISP_ROOT:-/srv/wisp}"/{repos,work,runs,agent-homes,temporal,ntfy}
```

You don't need to chown anything. At startup Wisp sets the permissions on `repos`, `work` and `runs`, and creates `agent-homes/<account>` for each account in the config, owned by the image's `agent` user (uid 1001) with mode `0700`. That's the only place the agent can write. If you do chown a home by hand, Wisp changes it back on the next start.

On the NUC, keep all of this on the NUC's own disk, not on a network share, since git worktrees and Temporal's SQLite file don't like network filesystems.

## 3. Writing config/application.yml

Spring loads `config/application.yml` from next to the jar, and `compose.yaml` mounts it read-only from the repo. Start from the example and set the repos and the Project you want Wisp to watch:

```bash
cp config/application-compose-example.yml config/application.yml
```

The example has one account, `mike`, pointed at `mikeciav/wisp-sandbox` and Project 2. For the real setup, start from `config/application-example.yml` instead, which also has the `stacey` account. The paths in it already match the mounts in `compose.yaml`, and the token files live under `/run/secrets`, which is `${WISP_ROOT}/credentials`. `config/application.yml` is git-ignored.

## 4. Starting it

Build and start all three services:

```bash
docker compose up -d --build
docker compose logs -f wisp
```

`wisp` waits for `temporal` to pass its healthcheck, so the first start takes a few seconds longer. In the logs you should see the `self-check` lines, then the workers and the schedule:

```
runtime directories ready repos=/srv/wisp/repos work=/srv/wisp/work agentHomes=/srv/wisp/agent-homes
self-check github ok account=mike login=<your GitHub login>
self-check project ok account=mike statusOptions=[...] missing=[]
self-check temporal ok target=temporal:7233 serverVersion=...
temporal workers started queues=wisp,wisp-agent
schedule wisp-poll created every=PT2M
```

The `project` line only appears for accounts that have a Project configured. On later starts the last line says `updated` instead of `created`. A WARN line starting with `self-check <part> FAILED` names the part that broke, without the token. A missing or too short token file stops Wisp at startup with `IllegalStateException: Account 'mike': github-token-file ...`, and `restart: unless-stopped` then keeps retrying until you fix the file.

Open the Temporal UI at `http://localhost:8233`. A `poll-...` workflow should appear every two minutes, and the `wisp-poll` schedule is listed under Schedules. The UI has no authentication, so `compose.yaml` publishes it on `127.0.0.1` only. To reach it from another machine, open an SSH tunnel and browse to `http://localhost:8233` on that machine:

```bash
ssh -L 8233:localhost:8233 you@nuc    # replace with your user and the NUC's hostname
```

## 5. Subscribing to notifications

Wisp posts notifications to the `ntfy` service (`http://ntfy` inside Compose) on each account's configured `ntfy-topic` (for example `wisp-mike` or `wisp-stacey`) when a PR opens, an issue is handed back, or a run pauses and resumes on a usage limit. An account with a blank `ntfy-topic` (or a blank `wisp.ntfy.base-url`) skips notifications.

`compose.yaml` publishes `ntfy` on port `8090` so phones on the home network (or over Tailscale) can reach it:

1. Install the **ntfy** app on Android (or open `http://<nuc-host>:8090` in a browser for desktop notifications).
2. Tap **+**, check **Use another server**, enter `http://<nuc-host>:8090` (or the NUC's Tailscale address when away from home), and enter your account's topic name (e.g. `wisp-mike`).
3. Verify delivery from the NUC:
   ```bash
   curl -d "hello from wisp" http://localhost:8090/wisp-mike
   ```

The message cache lives in `${WISP_ROOT}/ntfy/cache.db`, so notifications sent while a phone is briefly offline still arrive when it reconnects. Keep port `8090` on the home network or Tailscale only — do not expose it to the public internet without enabling ntfy authentication.

## 6. After a pause or a hand-back

When a run hits the usage limit, Wisp pushes the work-in-progress branch, posts a PAUSED comment and adds the `claude:paused` label. With `auto-resume: true` it picks the issue up again once the window resets. With `false`, or after a hand-back (the issue ends up as `claude:needs-human`, or "Needs human" on the board), a human has to re-trigger it.

To re-trigger, read the comment first, since it says what got in the way. Then put the issue back the way it started: move it to "Ready for Claude" on the board, or re-add `claude:auto` for a label-driven repo, and take off `claude:needs-human` and `claude:paused`. The next poll, within two minutes, starts a new run.

## 7. Automatic updates on the NUC

`deploy/nuc-update.sh` checks for updates, pre-pulls and pre-builds images while Wisp keeps running, pauses the `wisp-poll` schedule, waits until no active workflow or `agent` process is running, applies `docker compose up -d`, and unpauses `wisp-poll`. Workflows sleeping on a usage-limit pause (or waiting in review) do not block an update, and a schedule that was already paused in the Temporal UI is left paused.

It supports two modes via `WISP_UPDATE_MODE`:

- `branch` (default): fast-forwards `origin/main` (or `WISP_UPDATE_BRANCH`). Best for a QA stack that tracks every merged PR.
- `release`: fetches tags from `origin`, picks the highest stable semver tag matching `vX.Y.Z` (ignoring pre-releases such as `v0.2.0-rc.1`), and checks out that tag detached. Best for production, so cutting a GitHub Release promotes QA to production.

Install the user `systemd` units once on the NUC (adjust the path in `wisp-update.service` if the repo is not at `~/code/wisp`):

```bash
mkdir -p ~/.config/systemd/user
cp ~/code/wisp/deploy/systemd/wisp-update.{service,timer} ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now wisp-update.timer
sudo loginctl enable-linger "$USER"
```

To run production in `release` mode, add `Environment=WISP_UPDATE_MODE=release` under `[Service]` in `~/.config/systemd/user/wisp-update.service`, then `systemctl --user daemon-reload`.

`enable-linger` keeps user timers running after you disconnect from SSH and across reboots. Check recent runs with:

```bash
systemctl --user status wisp-update.timer
journalctl --user -u wisp-update.service -n 50 --no-pager
```

Because `wisp-update.service` executes `deploy/nuc-update.sh` directly from the checkout, future updates to the script take effect automatically. Note that `branch` mode trusts whatever is merged to `main` — keep `main` restricted to manual merges.

## 8. Running local, QA, and production side by side

Wisp supports optional instance-level label filtering (`wisp.filter`) and parameterized Compose ports so you can isolate three environments cleanly:

| Environment | Where it runs | Code source | Repos | `wisp.filter` |
|---|---|---|---|---|
| **Local dev** | Mac (`compose.mac.yaml`) | Checked-out feature branch | Sandbox repo | `required-label: test-only` |
| **QA** | NUC (`~/code/wisp-qa`) | `main` (`WISP_UPDATE_MODE=branch`) | Sandbox repo | `excluded-labels: [test-only]` |
| **Production** | NUC (`~/code/wisp`) | Latest `vX.Y.Z` tag (`WISP_UPDATE_MODE=release`) | Real repos | `excluded-labels: [test-only]` |

`wisp.filter` applies to both label-triggered (`claude:auto`) and Project-triggered issues, and matches labels case-insensitively.

To add a side-by-side QA stack on the same NUC as production:

1. Clone a second checkout (e.g. `~/code/wisp-qa`) and create its data folders under `/srv/wisp-qa/{repos,work,runs,agent-homes,temporal,ntfy,credentials}`.
2. Create `~/code/wisp-qa/.env` (git-ignored) so it uses its own Compose project, data root, and host ports:
   ```dotenv
   COMPOSE_PROJECT_NAME=wisp-qa
   WISP_ROOT=/srv/wisp-qa
   WISP_TEMPORAL_UI_PORT=8234
   WISP_NTFY_BIND=127.0.0.1:8091
   ```
3. Point `~/code/wisp-qa/config/application.yml` at the sandbox repo with `wisp.filter.excluded-labels: [test-only]`, then `docker compose up -d --build`.
4. Copy `wisp-update.{service,timer}` to `wisp-qa-update.{service,timer}`. In `wisp-qa-update.service`, set `ExecStart=%h/code/wisp-qa/deploy/nuc-update.sh`, `Environment=WISP_UPDATE_MODE=branch`, and `Environment=WISP_UPDATE_STATE_DIR=%h/.local/state/wisp-qa`. In `wisp-qa-update.timer`, update `Unit=wisp-qa-update.service`, then run `systemctl --user daemon-reload` and `systemctl --user enable --now wisp-qa-update.timer`.

## 9. Checks that only the NUC can do

The Mac run covers everything except the machine itself. Once the NUC is set up, check these three:

1. **The folders are on the NUC's disk.** `df "$WISP_ROOT"` should show a local device, and `ls -ld agent-homes/mike` should show the `agent` uid with `drwx------`.
2. **It survives a reboot.** Reboot the NUC, wait for Docker to come back, and run `docker compose ps`. All three services should be up without you running anything, because of `restart: unless-stopped`, and the `wisp-poll` schedule and any earlier workflows should still be in the Temporal UI, since the database is `${WISP_ROOT}/temporal/temporal.db`.
3. **One sandbox issue runs end to end.** Label an issue in the sandbox repo, then watch it go to a pull request. If that works, the NUC is ready.

Important note: don't run two Wisps against the same repo and Project at once, for example the Fly deployment and a Mac. Both would claim the same issue. Stop the Fly machine before you start the other one:

```bash
fly machine stop -a wisp-ap $(fly machines list -a wisp-ap -q)     # before the local run
fly machine start -a wisp-ap $(fly machines list -a wisp-ap -q)    # afterwards
```

Please don't use `fly scale count 0` for this, since it destroys the machine. The machine `fly scale count 1` creates afterwards comes up without the token files, so Wisp stops at startup until the next deploy.
