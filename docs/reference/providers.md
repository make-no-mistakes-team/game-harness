# Provider connections and accounting

GameHarness model selection is provider-agnostic. Development-run permission
for a specific model is governed separately by
[model runs](../development/model-runs.md); provider availability or valid
credentials never prove account entitlement or gameplay competence.

## Authentication ownership

The current launcher offers provider-supported browser OAuth and device-code
flows. Consumer subscriptions do not automatically grant arbitrary API access.
GameHarness never scrapes browser sessions or imports ambient third-party CLI
credentials.

The auth worker completes authorization and the manager stores credentials in
the private auth database. The frontend receives redacted status and catalog
choices; selected-account inference sessions resolve credentials directly for
the SDK. Tokens and authorization headers never enter prompts, logs, run
events, URLs, or frontend state.

OAuth login validates the provider HTTPS authorization endpoint (rejecting
embedded credentials, fragments, or unexpected hosts/paths), binds PKCE and
state to the loopback callback on `localhost:1455`, and supports device-code
login when a browser callback is impractical. Callback listeners expose no
gameplay routes.

`AuthManager` ([`src/auth/manager.ts`](../../src/auth/manager.ts)) owns
selected-account sessions independently of individual strategist calls.
Consumers register synchronous revoke and asynchronous drain handlers covering
startup and active transport. Logout, discovery refresh, account replacement,
and shutdown revoke before joining; failed drain keeps the account fenced and
blocks credential-store close.

## Transport and proxy settings

The auth and inference transport modules
([`src/auth/network.ts`](../../src/auth/network.ts),
[`src/auth/inference.ts`](../../src/auth/inference.ts)) honor standard proxy
and TLS environment variables (`HTTP_PROXY`, `HTTPS_PROXY`, `ALL_PROXY`,
`NO_PROXY`, lowercase equivalents, `NODE_EXTRA_CA_CERTS`, `SSL_CERT_FILE`, and
`SSL_CERT_DIR`). Keep loopback addresses direct via `NO_PROXY`.

At run start, `src/strategist/strategist.ts` resolves the explicit
`PROVIDER/MODEL` selection and dispatches asynchronous requests without a
per-run request cap. Request timeouts, refusals, or provider errors never halt
the local Java player.

## Optional System 1 tactical layer

Jev can suggest how to respond to threats, drops, a death or a stall.
The strategist never waits for a hint. It may include one recent answer in
one request if the situation still matches. It discards stale replies and
doesn't let Jev force an interruption or a change of plan.

To trace a hint, match its decision ID to the request's `systemOne` record,
then match the published plan ID to `plan_applied`. Inclusion proves the
strategist received the hint, not that it followed it. See the
[historical comparison](../evidence/survival.md#jev-and-the-7-december-nether-entry).

Set `TYPESAFE_API_KEY` or save the key in **Settings → Jev**.
The environment variable takes precedence. The CLI defaults to
`local/runtime/typesafe-api-key.txt`; the desktop uses its own runtime directory
unless both use the same `GAMEHARNESS_DATA_DIR`. For a manually created file,
use `chmod 600`. GameHarness ignores links, files owned by another user, and
files accessible to other users. Without a usable key, play continues locally.

`TYPESAFE_JEV_MODEL` and `TYPESAFE_API_URL` override the defaults. Requests to
non-local URLs honor the proxy environment variables.

## Request accounting

The strategist records requests, published plans, applied plans, and provider
errors separately. Each admitted inference call permits one transport
dispatch, including SDK recovery paths. Shutdown joins inference and checks
the final applied-plan receipt without counting it twice.

The v2 runner does not export token subtotals or monetary cost. Request counts
do not establish either quantity. Applied-plan receipts establish that advice
was accepted, not that the player achieved a resource goal.

Sources: [`src/auth/manager.ts`](../../src/auth/manager.ts),
[`src/auth/session.ts`](../../src/auth/session.ts),
[`src/auth/worker.ts`](../../src/auth/worker.ts),
[`src/auth/protocol.ts`](../../src/auth/protocol.ts),
[`src/strategist/strategist.ts`](../../src/strategist/strategist.ts), and
[`src/strategist/system-one.ts`](../../src/strategist/system-one.ts).
See [security](security.md) and [pinned packages](../upstream/packages.md).
