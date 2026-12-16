# Trust, access, and isolation

Run GameHarness on a trusted machine. The desktop API and video servers
listen on loopback, but other local processes can reach them. Don't expose
them through port forwarding, a reverse proxy or a shared development tunnel.

The host, Fabric mod and [pinned SDK](../upstream/packages.md) handle private
data. Treat model replies as untrusted. The strategist exposes a plan tool,
not a shell or filesystem. It checks task arguments before publishing a plan;
[`StrategistBridge`](../../mod/src/client/java/io/gameharness/survival/StrategistBridge.java)
checks the run, life and dimension. Java retains control of execution and
[local safety decisions](../survival/behavior.md).

## Data boundaries

The CLI uses `local/runtime/` for application data. The desktop defaults to
`runtime/` under Electron's `userData`. Set the same **absolute**
`GAMEHARNESS_DATA_DIR` for both to share the OAuth store, Jev key file and
Minecraft consent record. Choose a directory only your user can access.
Changing it does **not** move the checkout's server JAR and client cache
under `local/runtime/`, run history and worlds under `local/survival-agent/`,
or reservations and older runs under `local/survival-pilot/`.

### Minecraft access

Leave Minecraft EULA acceptance to the user. The desktop records explicit
consent before preparing the server. Both launch paths recognize the 1.21.4
record in the application data directory **or** the checkout's `local/runtime/`.
Do not fabricate consent or copy someone else's record.

GameHarness verifies official profiles online in both player modes. The
[Launcher helper](../../mod/bootstrap/launcher-auth.py) reads the selected
official account's cached token or looks for matching unlocked Secret Service
entries. Its stdout is a private credential pipe. Never run it in a terminal.
The [client launcher](../../src/minecraft/client.ts) checks the profile ID
and name against Minecraft Services and passes the verified credentials to
the Java bootstrap over stdin, not on the process command line.

[LAN continuation](../survival/lan.md) starts a two-player server on
`127.0.0.1` with an allowlist. **Local guest** uses `online-mode=false`.
The allowlist checks name-based UUIDs. Another process on this computer
can claim either name. Use this mode only on a trusted machine and keep
the port local. **Official Launcher profile** keeps online authentication
and checks both players' authenticated UUIDs.

The guest keeps the name `HarnessAgent`. GameHarness reads the host name
from the local login in the integrated server's log. In the copy, the host
uses a temporary name-based UUID. On save, GameHarness restores the original
UUID for player data, statistics and advancements. World references such
as pet ownership can still refer to a different UUID during guest play.

The single-player server binds to `127.0.0.1` with one player slot and
`online-mode=false`. The host verifies the client; the server itself does
not authenticate incoming players. Ordinary play uses
[filtered observations](../survival/perception.md). The
[verifier](../../src/agent/verify.ts) reads saved player data for a copied
world's baseline before launch and for final proof after a confirmed save
and shutdown. Keep this data out of gameplay decisions.

### Model requests and memory

Minecraft consent, provider login and permission to send gameplay data are
separate decisions. **With model** sends the selected objective and the
mod's live state as text to OpenAI. This includes the run identifier, world
coordinates, observations, inventory, tasks, receipts and death information.
Prompts can also include prior decisions, model notes, expedition experience
and a Jev hint. The strategist does not upload the recording or world save.

A configured [Jev key](providers.md#optional-system-1-tactical-layer) enables
a second recipient. Jev receives tactical questions and selected state,
including the goal, rounded player position, nearby landmarks, inventory,
threats and recent task results. Check both destinations before starting.
Choose **Player only** to avoid gameplay inference.

The [runner](../../src/agent/run.ts) keeps separate
`experience-primary.json` and `experience-parallel.json` files under
`local/survival-agent/` for ordinary model runs. Later runs in that checkout
and lane can reuse the numbers even after a change of account, model or
application data directory. Diagnostics, including ore reveal, don't read or
update these files.

Only bounded integers persist in [expedition experience](../../src/strategist/experience.ts):
counts, elapsed times, vertical gain and a format version. No locations,
world or player identifiers, action history or model prose cross runs through
these files. The reader rejects linked, foreign-owned, oversized, nonprivate
or malformed files; the strategist leaves a rejected file untouched. Raw
run evidence can still contain locations, identifiers and model notes.

## Local transport and desktop shell

The [Electron shell](../../desktop/main.cjs) checks its own backend's
readiness nonce before loading the UI. It enables sandboxing and context
isolation and disables Node integration in the renderer. Never launch with
`--no-sandbox`; see [setup](../setup.md).

The [backend](../../src/server/index.ts) checks `Host`, rejects cross-site
requests and requires a matching `Origin` when supplied. `GET /v1/ready` and
`GET /v1/session` need no prior session. The latter issues an eight-hour
`HttpOnly`, `SameSite=Strict` cookie and a CSRF token. Other `/v1/` routes,
including live video and history, require the cookie; mutations also require
`X-CSRF-Token`. These checks guard browser requests. They don't identify the
OS user or prevent another local client from obtaining its own session.

Each run uses its own Xvfb display and private `XAUTHORITY` file. Xvfb
doesn't listen on TCP. [Operator stop](../../src/agent/operator-stop.ts) checks the
active run's private owner record, process and display. The standalone
[live viewer](../../src/agent/watch.ts) and [review server](../../src/agent/reviews.ts)
serve video without a desktop session. They offer no gameplay controls.
Stop those servers when you finish viewing.

## Redaction and private storage

The [provider manager](providers.md#authentication-ownership) keeps OAuth
access and refresh tokens out of the UI snapshot. Settings can still show
account email, sign-in link and device code. It also handles a Jev key when
you enter it. The renderer can remember goal, mode and model preferences in
local storage. Treat screenshots and browser diagnostics as private.

Redact tokens, authorization headers, login codes, cookies, account details
and machine paths **before** writing diagnostics or sharing an error.
Never dump environments, worker pipes or raw HTTP bodies. The
[thought filter](../../src/strategist/thought-text.ts) recognizes some
credential and path patterns; it does not sanitize an entire run.

Keep databases and sidecars, worlds, live descriptors, plans, model summaries,
logs and recordings private. Git exclusions do not protect tracked files or
archives. Follow [publication rules](../development/publication.md) before
sharing material and [evidence rules](../development/model-runs.md) before
review or cleanup. Permission to run does not grant permission to publish
or delete the resulting evidence.
