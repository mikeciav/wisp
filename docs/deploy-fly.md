# Deploying Wisp on Fly.io for live testing

This runbook puts Wisp on Fly.io before the NUC exists, so you can test it live early: the image builds and runs, Wisp reaches both GitHub and Temporal from a real network, and it polls and works issues end to end. It's a test deployment, not the final home. Wisp logs a few `self-check` lines on startup, creates the `wisp-poll` schedule, and starts its workers. During testing the `fly` profile points it only at `mikeciav/wisp-sandbox` and Project 2, so it never acts on its own repo.

To run Wisp on your own machine instead, see [running.md](running.md).

Note that the Temporal dev server has no authentication. It is reachable only over your own Fly private network, which is acceptable for this test deployment, but it needs real auth before anything shared runs against it.

The setup is two Fly apps in the `iad` region:

- **`wisp-ap`**, aka Wisp itself. It has no public port, since nothing talks to it.
- **`wisp-ap-temporal`**, a dev-mode Temporal server with a small volume for its database. Wisp reaches it over Fly's private network at `wisp-ap-temporal.internal:7233`.

Temporal runs on a 512 MB shared VM. Wisp gets 1 GB, because each agent run starts a `claude` process next to the JVM. The JVM is capped at 40% of the machine's memory (`-XX:MaxRAMPercentage=40` in `deploy/entrypoint.sh`), which leaves the rest for `claude` and git. That only leaves room for one agent run at a time, so the `fly` profile sets `wisp.agent.max-concurrent: 1`. Revisit these numbers once there's real usage to go on.

`fly.toml` also sets `kill_timeout = "30s"`. On a deploy or restart Fly sends the stop signal and waits that long before killing the machine, which gives Wisp time to shut its workers down cleanly (they get up to 10 seconds) instead of being killed after Fly's default 5 seconds.

## 1. Creating and deploying the Temporal app

Create the app and its volume first, since Wisp checks Temporal on startup. Run these from the repo root:

```bash
fly apps create wisp-ap-temporal
fly volumes create temporal_data -a wisp-ap-temporal -r iad -s 1   # 1 GB, holds /data/temporal.db
```

Then deploy it from its own folder:

```bash
cd deploy/fly-temporal
fly deploy -a wisp-ap-temporal --ha=false   # one machine only - the volume can't be shared
```

Please don't deploy it from the repo root with `-c deploy/fly-temporal/fly.toml`, since Fly then builds from the root folder and picks up Wisp's `Dockerfile` instead of Temporal's. The deploy looks fine, but the machine runs Wisp and exits.

Important note: always pass `--ha=false`. By default Fly starts two machines for an app, and Temporal's volume can only attach to one, so a second machine would end up with no database. Wisp itself must be a single machine too, since two copies would both poll and start duplicate work.

Note that Fly's private network is IPv6 only, which is why the image starts the server with `--ip ::`. With the default (IPv4) bind, Wisp would never reach it.

The Temporal UI isn't public. To look at it, open a proxy and then browse to `http://localhost:8233`:

```bash
fly proxy 8233 -a wisp-ap-temporal
```

## 2. Setting the secrets

Wisp reads its tokens from files, and `fly.toml` mounts each Fly secret as a file under `/run/secrets`. You set the values yourself so they never pass through anyone else. You need two:

- **`MIKE_GITHUB_PAT`**, a classic personal access token with the `repo` and `project` scopes.
- **`MIKE_CLAUDE_TOKEN`**, the output of `claude setup-token`.

**Both secrets must be stored base64-encoded.** When `fly.toml` mounts a secret with `[[files]] secret_name`, Fly base64-decodes the stored value and writes the decoded bytes into the file (flyctl's own help for `--file-secret` says "The content of the secret must be base64 encoded"). A raw token isn't valid base64, so the machine either fails to start or ends up with a garbage file. Wisp then reads the decoded token from the file as before.

Build `~/wisp-secrets.env` from the clipboard, one token at a time. Copy the GitHub PAT, then run:

```bash
printf 'MIKE_GITHUB_PAT=%s\n' "$(pbpaste | tr -d '\r\n' | base64)" > ~/wisp-secrets.env
```

Copy the Claude token, then append it:

```bash
printf 'MIKE_CLAUDE_TOKEN=%s\n' "$(pbpaste | tr -d '\r\n' | base64)" >> ~/wisp-secrets.env
```

Then import both on the Wisp app and delete the file:

```bash
fly secrets import -a wisp-ap < ~/wisp-secrets.env && rm ~/wisp-secrets.env
```

The `tr -d '\r\n'` strips any trailing newline from the clipboard, so it doesn't end up inside the token. The `base64` here encodes a single line for typical token lengths (macOS `base64` doesn't wrap). The raw tokens never appear in argv or shell history: `pbpaste` and `base64` pass them through pipes, `printf` is a shell builtin (so its argument isn't visible in `ps`), and `fly secrets import` reads stdin. Please don't use `fly secrets set NAME=value`, since values given on the command line end up in your shell history and in the process list.

If you already imported raw values, re-import them in the base64 form above. Importing the same names overwrites the old values.

### Secrets also reach the process as environment variables

Fly gives every app secret to the machine as an environment variable as well, even ones that are only referenced by `[[files]]`. Wisp's rule is that tokens live in files only, so the image starts through `/app/entrypoint.sh`. It unsets every variable named in `WISP_FILE_SECRETS` (set in `fly.toml` `[env]` to `MIKE_GITHUB_PAT MIKE_CLAUDE_TOKEN`), unsets `WISP_FILE_SECRETS` itself, and then `exec`s the JVM. The Java process, and any child it spawns, never sees those variables. If you add another file-mounted secret, add its name to `WISP_FILE_SECRETS` too.

Note that setting secrets may restart the machine, so don't be surprised if `wisp-ap` redeploys when you import them.

## 3. Setting up manual deploys from GitHub Actions

The workflow in `.github/workflows/deploy.yml` runs on manual dispatch (`workflow_dispatch`), runs the tests, and deploys `wisp-ap` when run on `main`. It does not deploy on push to `main`, so Fly will not start alongside the NUC auto-updater. It needs a deploy token, and a deploy token is scoped to one app, which is safer than a full account token.

Create it with an expiry and pipe it straight into GitHub, so it never lands in your clipboard or shell history:

```bash
fly tokens create deploy -a wisp-ap --expiry 2160h | gh secret set FLY_API_TOKEN -R mikeciav/wisp
```

The whole `FlyV1 ...` string it prints is the token, including the `FlyV1` part. `2160h` is 90 days, so put a reminder in your calendar and rotate it before it expires: run the same command again, which overwrites the repo secret. Also note that `FLY_API_TOKEN` is a repo-level secret, so a workflow on any branch could read it. Moving it into a GitHub Environment restricted to `main` is a sensible hardening step for later; the deploy job already only runs on `main`. Don't forget that the Temporal app is not part of this workflow - it's deployed by hand, as in step 1.

## 4. Turning off Fly's own GitHub auto-deploy

Fly's GitHub integration created `wisp-ap` and may be set to deploy on every push. Turn it off, since otherwise each push deploys twice, and Fly's copy skips the test job. Open the app's page in the Fly dashboard, go to the GitHub integration settings, and disable auto-deploy. Please don't delete the app itself, since the workflow deploys into it.

## 5. Deploying Wisp

Trigger the workflow on `main` (`gh workflow run deploy --ref main`), or run it by hand from the repo root:

```bash
fly deploy -a wisp-ap --ha=false   # builds the image remotely and starts Wisp
```

## Confirming it worked

First check there is exactly one machine:

```bash
fly machines list -a wisp-ap   # should list a single machine
```

Read the logs:

```bash
fly logs -a wisp-ap
```

If everything is set up correctly, you should see three kinds of line shortly after startup:

```
self-check github ok account=mike login=<your GitHub login>
self-check project ok account=mike statusOptions=[...] missing=[]
self-check temporal ok target=wisp-ap-temporal.internal:7233 serverVersion=...
```

Here's how to read them:

- **`github ok`** means the PAT is mounted and GitHub accepted it.
- **`project ok`** means Project 2 was found. Note that `missing` lists any configured status names that aren't on the board, so `missing=[]` is what you want. Add the missing columns to the board if it isn't empty.
- **`temporal ok`** means the Temporal app is up and reachable over the private network.

Right after those, you should see the workers come up:

```
runtime directories ready repos=/srv/wisp/repos work=/srv/wisp/work agentHomes=/srv/wisp/agent-homes
temporal workers started queues=wisp,wisp-agent
schedule wisp-poll created every=PT2M
```

On later deploys the schedule line says `updated` instead of `created`. In the Temporal UI, a `poll-...` workflow should appear every two minutes. If Temporal can't be reached, Wisp logs an ERROR line starting with `schedule wisp-poll could not be created or updated` and keeps retrying in the background, waiting 5 seconds at first and doubling up to 5 minutes. Later failures are WARN lines. Polling starts as soon as one attempt succeeds, with no restart needed.

A self-check failure shows up as a WARN line starting with `self-check <part> FAILED`, with the error class and message but never the token. A failed check doesn't stop Wisp, so fix the cause and redeploy.

A missing, unreadable or too short (under 8 characters) token file is different: the startup guard throws and the app exits, and the machine restart-loops until Fly gives up. This is what a first deploy with no secrets, or with wrongly encoded ones, looks like. If there are no `self-check` lines at all, look in `fly logs -a wisp-ap` for `IllegalStateException: Account 'mike': github-token-file ...`.
