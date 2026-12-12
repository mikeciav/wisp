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
fly volumes create temporal_data -a wisp-ap-temporal -r iad -n 1   # holds /data/temporal.db
```

Then deploy it from its own folder:

```bash
cd deploy/fly-temporal
fly deploy -a wisp-ap-temporal   # builds the image and starts the dev server
```

Note that Fly's private network is IPv6 only, which is why the image starts the server with `--ip ::`. With the default (IPv4) bind, Wisp would never reach it.

The Temporal UI isn't public. To look at it, open a proxy and then browse to `http://localhost:8233`:

```bash
fly proxy 8233 -a wisp-ap-temporal
```

## 2. Setting the secrets

Wisp reads its tokens from files, and `fly.toml` mounts each Fly secret as a file under `/run/secrets`. You set the values yourself so they never pass through anyone else. You need two:

- **`MIKE_GITHUB_PAT`**, a classic personal access token with the `repo` and `project` scopes.
- **`MIKE_CLAUDE_TOKEN`**, the output of `claude setup-token`.

Set both on the Wisp app:

```bash
fly secrets set -a wisp-ap MIKE_GITHUB_PAT=<your PAT> MIKE_CLAUDE_TOKEN=<your token>
```

Important note: `fly secrets set` on an app that has no machines yet only stages the values. They show up in the container after the first deploy, so a missing file on the very first boot is expected until then.

## 3. Setting up auto-deploy from GitHub Actions

The workflow in `.github/workflows/deploy.yml` runs the tests on every push to `main` and then deploys `wisp-ap`. It needs a deploy token, and a deploy token is scoped to one app, which is safer than a full account token.

Create the token:

```bash
fly tokens create deploy -a wisp-ap
```

Then store the output as a repo secret named `FLY_API_TOKEN` (Settings, then Secrets and variables, then Actions). Don't forget that the temporal app is not part of this workflow - it's deployed by hand, as in step 1.

## 4. Turning off Fly's own GitHub auto-deploy

Fly's GitHub integration created `wisp-ap` and may be set to deploy on every push. Turn it off, since otherwise each push deploys twice, and Fly's copy skips the test job. Open the app's page in the Fly dashboard, go to the GitHub integration settings, and disable auto-deploy. Please don't delete the app itself, since the workflow deploys into it.

## 5. Deploying Wisp

Either push to `main` and let the workflow do it, or run it by hand from the repo root:

```bash
fly deploy -a wisp-ap   # builds the image remotely and starts Wisp
```

## Confirming it worked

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
