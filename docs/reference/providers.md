# Provider connections and accounting

The CLI accepts `PROVIDER/MODEL` syntax, but the strategist currently supports
only `openai-codex` models discovered for the connected account. Jev is a separate,
optional service.

See [setup](../setup.md) for sign-in and [security](security.md#data-boundaries)
for what leaves the machine. The [run policy](../development/model-runs.md)
distinguishes ordinary play from an explicitly bounded experiment.

## Authentication ownership

The [OAuth worker](../../src/auth/worker.ts) uses the
[pinned SDK](../upstream/packages.md) for browser login with PKCE and a
state-checked callback on `localhost:1455`, or device login without a local
callback. The [login protocol](../../src/auth/protocol.ts) limits sign-in
links to the expected HTTPS endpoints on `auth.openai.com`. The worker sends
the grant to its parent over a private pipe. Do not capture its output.
Each login gets an empty private home and working directory, removed after
the worker exits. This lets SDK initialization work for users without a
system home entry and prevents its dotenv loader from reading personal profiles.

Browser login requires the browser and backend to share `localhost:1455`.
For a remote backend, use device login. Forwarding the application's port
alone does not forward the browser callback.

[`AuthManager`](../../src/auth/manager.ts) stores grants in
`auth/gameharness.sqlite` under the application data directory. It sets the
auth directory to `0700` and the database and its SQLite sidecars to `0600`.
On startup it selects the most recently authorized saved Codex account and
starts discovery. Opening the desktop can therefore contact OpenAI before
you start a run. With no saved account, discovery waits for sign-in.

The desktop checks the connected account's [Codex catalog](../../src/auth/catalog.ts)
every five minutes. **Refresh models** in Settings checks immediately. A
temporary network failure keeps the last usable list and retries in a minute.
An access denial clears the list. Only advertised text models that can use
tools belong in the picker. A ChatGPT web selection isn't proof of Codex
access. Discovery and inference use the same client version; new server
requirements can still require a GameHarness update.

The desktop requires a current catalog match before launch. The runner opens
its own manager and checks the requested model and reasoning level again.
An explicit level must be advertised for that model and supported by the
client. If the check fails, the game won't start. **Auto** leaves the effort to the
provider. The runner still requires discovery and keeps the selected model.
A [session](../../src/auth/session.ts) pins one account and checks the
model, API and endpoint each time the SDK requests credentials. It does not import another
CLI's login or fall back to an ambient OpenAI key.

Background checks leave active sessions alone. Manual refresh, account
replacement, logout and shutdown revoke that manager's sessions before
waiting for consumers and outstanding credential operations.
Cancellation can end a caller's wait while a token refresh is still saving.
A failed drain leaves the session restricted and blocks clean database close.
**Disconnect** checks that no active Codex rows remain in this store. It
doesn't revoke access at the provider, erase backups or stop a separate CLI run.

## Transport and proxy settings

The [worker environment](../../src/auth/network.ts) passes through
`HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`, `NO_PROXY`, their lowercase forms,
`NODE_EXTRA_CA_CERTS`, `SSL_CERT_FILE` and `SSL_CERT_DIR`. The
[desktop](../../src/server/survival-agent.ts) also forwards these to the model
runner. Discovery and [Codex inference](../../src/auth/inference.ts) use the
SDK and runtime network settings. Passing a variable through does not mean
every client interprets it the same way.

Keep `localhost,127.0.0.1,::1` in `NO_PROXY`. The
[Minecraft client](../../src/minecraft/java-network.ts) translates proxy
settings separately: it accepts HTTP proxy URLs without credentials, uses
`ALL_PROXY` as a fallback and bypasses loopback.

## Optional System 1 tactical layer

A configured key enables [Jev](../../src/strategist/system-one.ts)
automatically. Calls can start once the main strategist has a session.
Without a key, the main strategist still runs. Jev cannot replace it.

**Settings → Jev** saves `typesafe-api-key.txt` in the
[application data directory](security.md#data-boundaries). **Connected** means
a key was found, not that the service accepted it. A nonblank `TYPESAFE_API_KEY`
takes precedence and disables saving or removing the file in Settings.
For a manually created file, use `0600`. The reader accepts only a regular
file you own, at most 4 KiB, with one hard link and no group or other
permissions. It won't follow a symbolic link.
To run without Jev, make sure neither source supplies a key to the runner.

`TYPESAFE_JEV_MODEL` overrides `jev-latest`. `TYPESAFE_API_URL` replaces the
entire endpoint (default `https://api.typesafe.ai/v1/systemone`). Use only a
trusted endpoint: it receives the bearer key and gameplay data. The code
doesn't enforce HTTPS or restrict the destination.

For HTTP(S) URLs on `localhost`, `127.0.0.1` or `[::1]`, Jev sets no
explicit proxy. Otherwise it picks the first nonempty value from
`HTTPS_PROXY`, `https_proxy`, `HTTP_PROXY`, `http_proxy`. That selection
doesn't consult `ALL_PROXY` or `NO_PROXY`.

Jev can advise on danger, drops, recovery and stalls. The strategist can use
an answer once within 100 ticks and five seconds. It never waits for advice.
Only one tactical call can be pending.

When planned work runs out, the actor ranks nearby opportunities. It takes
a clear first choice immediately. For a tie, Jev can choose among the best
options using current observations, equipment, work and outcomes. The actor
chooses locally after eight ticks or immediately with advice disabled.
A missing, invalid or low-confidence reply cannot veto a safe action.
The actor rechecks the ID, life, visit, dimension, age, footing and need. It can
look from a new vantage, retrieve a drop or gather one nearby resource.
Safety and the main plan take priority. During a custom objective the
first check can only inspect unresolved footing from the current stance.
A partial, unpositioned order can also justify a short matching search
or pickup. Prepared orders and ore reveal disable this extra authority.
Compare `system1_work` with `fast_work`, `fast_start` and `fast_finish`.
Check `selectedBy` on the start event and verify the actual gain.

In the private strategist event log, match `system1_decision.decisionId` to
the request's `systemOne.decisionId`. Status `included` means the host put
the hint in the prompt, even if the request failed. For a published plan,
match `plan_published.planId` to `plan_applied`. Neither event proves the
model followed the hint. See the
[historical comparison](../evidence/jev.md#jev-and-the-7-december-nether-entry).

## Context and compaction

GameHarness enables Extended Context when the connected account and SDK
support it. The launcher shows the usable input budget. When the limits
differ, [catalog discovery](../../src/auth/catalog.ts) uses the smaller
supported window and reserves space for the reply and overhead. A listed
maximum doesn't establish that a request of that size will succeed.

The [conversation](../../src/strategist/conversation.ts) initially aims for
96,000 tokens or the smaller input budget. It keeps whole exchanges through
a visit. An inspection gets its answer. A submitted plan gets the player's
acceptance or refusal. Later observations show what the player accomplished.

As that budget approaches, supported sessions can send the completed
history to the same provider for [background compaction](../../src/auth/compaction.ts).
The player continues to act. A result can replace only the exact prefix it
summarized. Later orders and receipts stay in sequence. When the result
is late, unsupported or unusable, the next request gets a local handoff
with recent decisions, intent and any outstanding inspection. A death
or dimension change also starts a new conversation with fresh observations.

## Request accounting

Each foreground request allows at most one inference dispatch. Discovery,
token refresh, optional Jev calls, Wiki reads and compaction have separate
accounting. Keep `PI_CODEX_WEBSOCKET` and `PI_REQ_DEBUG` off for gameplay.
The host refuses SDK replays, redirects and request logging.

The strategist allows 40 seconds for a decision. A transport failure gets
one retry after a short delay, with a 15-second timeout. Quota, account
denials and permanent request errors stop play. For a persistent network
outage, see [recovery](../survival/recovery.md#model-connection-loss).

In `outcome.json`, `strategy.requests` counts attempted foreground calls,
including inspections and reconnect checks. `strategy.usage` counts
dispatches and separately reports coverage for each token counter.
`strategy.compaction` tracks additional requests, local handoffs and native
results used. `strategy.wiki` counts lookups when enabled. `systemOne`
records tactical calls. Missing usage is unknown. Counts don't tell you cost.

Compare `plansPublished` with `plansApplied`. Only the latter requires observed
acceptance. A check at shutdown catches a final acknowledgment. Verify task
results separately in the [attempt evidence](../development/workflow.md#trace-a-decision).
