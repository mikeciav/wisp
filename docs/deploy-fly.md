# Deploying the Wisp smoke test on Fly.io

This runbook puts Wisp on Fly.io before the NUC exists, so you can prove two things early: the image builds and runs, and Wisp can reach both GitHub and Temporal from a real network. It's a smoke test, not the final home - Wisp only logs a few `self-check` lines and stays up, it doesn't pick up issues yet.

The setup is two Fly apps in the `iad` region:

- **`wisp-ap`**, aka Wisp itself. It has no public port, since nothing talks to it.
- **`wisp-ap-temporal`**, a dev-mode Temporal server with a small volume for its database. Wisp reaches it over Fly's private network at `wisp-ap-temporal.internal:7233`.

Both run on a 512 MB shared VM for the smoke test. That's plenty for a service that only logs a few lines. It gets sized up once agent runs start, based on real usage.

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

Put the two values in a file, say `wisp-secrets.env`, outside the repo, one `NAME=value` per line, then import them on the Wisp app:

```bash
fly secrets import -a wisp-ap < ~/wisp-secrets.env   # reads NAME=value lines from stdin
```

Delete the file afterwards (or pipe from `pbpaste` instead). The best approach is stdin rather than `fly secrets set NAME=value`, since values given on the command line end up in your shell history and in the process list (argv), where other users on the machine can see them.

Note that setting secrets may restart the machine, so don't be surprised if `wisp-ap` redeploys when you import them.

## 3. Setting up auto-deploy from GitHub Actions

The workflow in `.github/workflows/deploy.yml` runs the tests on every push to `main` and then deploys `wisp-ap`. It needs a deploy token, and a deploy token is scoped to one app, which is safer than a full account token.

Create the token:

```bash
fly tokens create deploy -a wisp-ap
```

Then store the output as a repo secret named `FLY_API_TOKEN` (Settings, then Secrets and variables, then Actions). Don't forget that the Temporal app is not part of this workflow - it's deployed by hand, as in step 1.

## 4. Turning off Fly's own GitHub auto-deploy

Fly's GitHub integration created `wisp-ap` and may be set to deploy on every push. Turn it off, since otherwise each push deploys twice, and Fly's copy skips the test job. Open the app's page in the Fly dashboard, go to the GitHub integration settings, and disable auto-deploy. Please don't delete the app itself, since the workflow deploys into it.

## 5. Deploying Wisp

Either push to `main` and let the workflow do it, or run it by hand from the repo root:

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
- **`project ok`** means project 1 was found. Note that `missing` lists any configured status names that aren't on the board, so `missing=[]` is what you want. Add the missing columns to the board if it isn't empty.
- **`temporal ok`** means the Temporal app is up and reachable over the private network.

A failure shows up as a WARN line starting with `self-check <part> FAILED`, with the error class and message but never the token. Wisp keeps running either way, so fix the cause and redeploy.
