# GameHarness walkthrough

Choose a goal and watch an agent play Minecraft Java 1.21.4 in first person.
With a model connected, you can follow the plan live and use the replay
to see where the player changed course.

This guide covers [`main` at `47d1a78e`](https://github.com/make-no-mistakes-team/game-harness/tree/47d1a78e1435ce654b2c3caa941c4ee4ce512ab1).
The player has crafted a diamond pickaxe and entered the Nether in
[separate fresh Survival worlds](evidence/survival.md#verified-goals-and-later-failures).
A complete run from spawn to credits remains unverified.

Two features are outside this snapshot. [Play together](https://github.com/make-no-mistakes-team/game-harness/pull/26)
adds a second player that takes requests in chat. The [Dragon fight](https://github.com/make-no-mistakes-team/game-harness/pull/27)
starts in the End with equipment already supplied.

## Try a short run

Follow [setup](setup.md) once, including the official Launcher sign-in and
server preparation. In **New run**, select **Wooden pickaxe** and **Player only**,
then **Start run**. This mode needs no model account.

```mermaid
flowchart LR
    Goal[Choose a goal] --> Local[Player only]
    Goal --> Model[With model]
    Local --> Run[Start run]
    Model --> Run
    Run --> Watch[Watch live]
    Watch --> Result[Check result]
    Result --> Replay[Watch replay]
    Result -->|Eligible save| Continue[Continue this world]
```

Press **E** to check **Inventory**. The player must craft the pickaxe and keep it.
Wait for **Goal verified** on the result card, then choose **Watch replay**
in **History**. If the run stops early, check the
[conditions for continuing a save](survival/recovery.md#clean-continuation).

For a longer run, choose **Nether portal**. In the replay, look for the
player building the portal, lighting it and crossing into the Nether.
The [verifier](../src/agent/verify.ts) checks the player's actions against
statistics and advancements in the saved world. Lighting the portal alone
doesn't count as entry. Compare the [verified run on 1 December](evidence/survival.md#verified-goals-and-later-failures)
with the [18 December attempt](evidence/survival.md#portal-trial-with-a-continuation-18-december-2026),
where the player had a bucket and flint and steel but never placed a portal block.

## What happens while the model thinks?

In **With model**, the planner can pick a construction site. If a zombie
attacks during the build, the Java controller can interrupt the task and
defend the player while a request is still in flight.

```mermaid
sequenceDiagram
    participant World as Minecraft server
    participant Client as Fabric mod
    participant Host as Bun runner
    participant Model as OpenAI model
    World->>Client: World updates
    Client->>Host: state.json with observations and task results
    Host->>Model: Goal and current state
    Client->>World: React to danger
    World->>Client: Updated player state
    Client->>Host: Latest observations
    Model-->>Host: Proposed tasks
    alt Same life and task context
        Host->>Client: Publish plan.json
        Client->>Host: Accept or reject after a second check
        opt Accepted
            Client->>World: Execute tasks
        end
    else Context changed
        Host->>Host: Discard stale reply
    end
    Note over World,Host: After the server saves and stops
    Host->>Host: Check actions against the save
```

In an [earlier run](evidence/jev.md), the player drowned and respawned.
Only then did the model suggest swimming up for air.
The [strategist](../src/strategist/strategist.ts) now checks the current
life before publishing a plan. The
[client](../mod/src/client/java/io/gameharness/survival/StrategistBridge.java)
checks again before changing its queue. A respawn can happen between those
two checks. The [decision loop](reference/architecture.md#decision-loop)
also covers changes of dimension and work already in progress.

Keeping reflexes local lets the player act during model delays. It also
means that each new skill needs a [client implementation](reference/architecture.md#client-ownership)
before the model can use it.

## Repeat the checks

[CI passed on this snapshot](https://github.com/make-no-mistakes-team/game-harness/actions/runs/51170665892).
After [installing dependencies](../README.md#install-and-launch), run the
following commands from the repository root. They use test data and need
neither a running game nor a model account.

```sh
bun test tests/survival-agent-system-one-context.test.ts -t "drops pre-respawn plans"
bun test tests/survival-agent-verify.test.ts tests/survival-agent-experience.test.ts
bun test tests/survival-agent-crash-autosave.test.ts
```

| Case | Expected result |
| --- | --- |
| [A reply arrives after respawn](../tests/helpers/strategist-tactical.fixture.ts) | The stale plan is discarded. The next plan targets life 2. |
| [A previous attempt built the portal](../tests/survival-agent-verify.test.ts) | Old construction alone cannot prove a new win. |
| [Invalid experience data](../tests/survival-agent-experience.test.ts) | The reader rejects unexpected text and symbolic links. |
| [Recovery after a crash](../tests/survival-agent-crash-autosave.test.ts) | An eligible autosave can be reused without rewriting the original history or inheriting a win. |

## Recordings and provider access

Recordings and worlds stay under `local/survival-agent/` in the checkout.
Open **History** to find a replay. Keep the run directory private. It can
contain coordinates, account identifiers and model notes.

For model play, sign in under **Settings → OpenAI**. Configure the
[optional Jev key](reference/providers.md#optional-system-1-tactical-layer)
under **Settings → Jev**. OpenAI receives the goal and text observations.
If enabled, Jev receives selected game state for tactical advice. The
recording and world save stay on the computer. See
[data boundaries](reference/security.md#data-boundaries) for storage and access.
