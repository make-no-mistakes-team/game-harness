# Provider connections and accounting

The CLI accepts `PROVIDER/MODEL` syntax, but the strategist currently supports
only `openai-codex` models discovered for the connected account. Jev is a separate,
optional service. **Player only** uses neither service for gameplay.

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
client. If the check fails, the game won't start. **Auto** sends no effort
override and allows play to start during discovery. If the provider is
unavailable, the runner reports `provider_unavailable` rather than switching
models. A [session](../../src/auth/session.ts) pins one account and checks the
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

In model mode, a configured key enables [Jev](../../src/strategist/system-one.ts)
automatically. Calls can start once the main strategist has a session.
Without a key, the main strategist still runs. Jev cannot replace it.

**Settings → Jev** saves `typesafe-api-key.txt` in the
[application data directory](security.md#data-boundaries). **Connected** means
a key was found, not that the service accepted it. A nonblank `TYPESAFE_API_KEY`
takes precedence and disables saving or removing the file in Settings.
For a manually created file, use `0600`. The reader accepts only a regular
file you own, at most 4 KiB, with one hard link and no group or other
permissions. It won't follow a symbolic link.
Set `GAMEHARNESS_DISABLE_JEV=1` for a terminal run without Jev, even with a saved key.

`TYPESAFE_JEV_MODEL` overrides `jev-latest`. `TYPESAFE_API_URL` replaces the
entire endpoint (default `https://api.typesafe.ai/v1/systemone`). Use only a
trusted endpoint: it receives the bearer key and gameplay data. The code
doesn't enforce HTTPS or restrict the destination.

For HTTP(S) URLs on `localhost`, `127.0.0.1` or `[::1]`, Jev sets no
explicit proxy. Otherwise it picks the first nonempty value from
`HTTPS_PROXY`, `https_proxy`, `HTTP_PROXY`, `http_proxy`. That selection
doesn't consult `ALL_PROXY` or `NO_PROXY`.

The strategist can ask about danger, a drop, death recovery or a stall while
waiting for its own next request. It never waits for a Jev answer. Only one
call can be pending. A matching answer can enter one prompt, within both
100 game ticks and five seconds of starting the call. A pending answer misses
that prompt and cannot carry over. Even a high interruption score cannot
trigger a request or replace the queue.

In the private strategist event log, match `system1_decision.decisionId` to
the request's `systemOne.decisionId`. Status `included` means the host put
the hint in the prompt, even if the request failed. For a published plan,
match `plan_published.planId` to `plan_applied`. Neither event proves the
model followed the hint. See the
[historical comparison](../evidence/jev.md#jev-and-the-7-december-nether-entry).

## Context and compaction

GameHarness uses Extended Context when the connected account and SDK support
it. The [strategist](../../src/strategist/conversation.ts) keeps complete
exchanges in memory for the current visit. A plan enters the conversation
only after the player accepts it. Later observations show what succeeded.

The strategist uses the full input budget available to the account and
model after reserving space for the reply and request overhead. As the
history grows, the provider can [compact](../../src/auth/compaction.ts)
it in the background. Later exchanges stay in order. If the result
is late or unusable, the strategist carries forward recent decisions and
notes instead. A death or dimension change also starts a new conversation
with fresh observations. Closing the run discards its conversation.

## Request accounting

The [strategist](../../src/strategist/strategist.ts) counts a request before
dispatch. Each request allows **at most one** Codex inference fetch over
server-sent events. The transport refuses SDK replays and HTTP redirects. An enabled
`PI_CODEX_WEBSOCKET` conflicts with this transport. Discovery, token refresh
and Jev calls are separate from that count. `strategy.compaction` reports
background requests and how often the strategist used their results.

The strategist sets a 40-second request timeout and backs off after repeated
transport failures. Local play continues while it waits. The runner sets no
per-run request cap. It reports Jev calls and errors separately under
`systemOne`. Request counts do not measure tokens or cost.

`providerErrors` can include invalid plans and publication failures. Compare
`plansPublished` with `plansApplied`: the latter counts receipts observed
from Java, including a final check at shutdown without double counting. A
receipt shows that Java picked up the plan, not that it completed the tasks
or verified the goal.
