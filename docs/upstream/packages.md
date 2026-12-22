# Pinned OMP packages and reuse boundaries

GameHarness pins four `@oh-my-pi/*` packages to **19.8.8** in
[`package.json`](../../package.json). Keep the exact versions and integrity
hashes in [`bun.lock`](../../bun.lock) when updating the SDK.
The [local patch](../../patches/) disables request dumps on provider errors.
Check that protection again before replacing it.

| Direct package | Where GameHarness uses it |
| --- | --- |
| [`@oh-my-pi/pi-ai`][npm-ai] | OAuth in the [login worker](../../src/auth/worker.ts), credential storage and provider streams |
| [`@oh-my-pi/pi-agent-core`][npm-agent] | `Agent` in [AuthManager.createAgent](../../src/auth/manager.ts) and the tokenizer and compaction helpers |
| [`@oh-my-pi/pi-catalog`][npm-catalog] | Authenticated Codex model discovery, model descriptors and reasoning effort checks |
| `@oh-my-pi/pi-utils` | Cancellation, environment flags and controls for SDK logging |

`pi-agent-core` also depends on `snapcompact`, a TypeScript package.
`pi-natives` loads platform-specific bindings. Install dependencies on the
[host](../setup.md) where you run GameHarness. Keep the matching native
package even though the lockfile lists platform packages as optional.

## Reuse boundaries

The [Survival strategist](../../src/strategist/strategist.ts) calls the
selected account's stream directly. It does not hand gameplay to an OMP
`Agent`. The [transport wrapper](../../src/auth/inference.ts) calls
`streamSimple` and limits each admitted request to one inference dispatch.

A stream can return a completed tool call and then fail. Check the terminal
`stopReason` even if no exception was thrown. The strategist rejects errors
and aborts, checks the plan arguments, then rechecks the player's life,
dimension and tick before publishing a plan. The tool schema alone grants
no execution authority.

Catalog metadata cannot establish live provider access or account entitlement.
Keep upstream coding-agent CLI tools, terminal UIs, unrestricted `eval`
helpers and ambient workspace credentials out of GameHarness. See
[providers](../reference/providers.md) and [security](../reference/security.md).

## Upstream source audit

The 20 October 2026 audit inspected
[`2220e58146ebe31508e7a216242840d373e082d0`][source]. A matching version
string does not prove that an npm package was built from that commit.
Check the installed package's [licenses and notices](licenses.md) before
redistribution.

Upstream source references: [AI exports][exports], [Agent options][agent],
[tool/event contracts][tools], [context/schema types][types], and
[argument validation][validation].

## Credential-free smoke baseline

An earlier import check against 18.12.3 covered module loading, tool schema
validation and pre-call gating without contacting a provider. Some sample
prices were unknown or zero. Neither result establishes live access, actual
cost or gameplay performance.

For current examples, the [inference tests](../../tests/evaluation-inference.test.ts)
use synthetic credentials and local responses to exercise dispatch limits,
including the case where a tool call completes before the stream fails.

[source]: https://github.com/can1357/oh-my-pi/tree/2220e58146ebe31508e7a216242840d373e082d0
[npm-ai]: https://registry.npmjs.org/@oh-my-pi%2Fpi-ai/19.8.8
[npm-agent]: https://registry.npmjs.org/@oh-my-pi%2Fpi-agent-core/19.8.8
[npm-catalog]: https://registry.npmjs.org/@oh-my-pi%2Fpi-catalog/19.8.8
[exports]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/packages/ai/src/index.ts#L1-L72
[agent]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/packages/agent/src/agent.ts#L110-L191
[tools]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/packages/agent/src/types.ts#L1100-L1293
[types]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/packages/ai/src/types.ts#L1580-L1682
[validation]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/packages/ai/src/utils/validation.ts#L1993-L2068
