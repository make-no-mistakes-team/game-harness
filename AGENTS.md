# Repository instructions

GameHarness is a Minecraft Java Survival player. Start at [docs/index.md](docs/index.md).
For product scope, gameplay, model strategy or verification changes, read the
[behavior contract](docs/survival/behavior.md). The selectable milestones are
checks on a general player, not a script to follow.

For every feature or fix, follow the [contributor workflow](docs/development/workflow.md)
before editing. Research the mechanism, compare approaches and define what
would prove the change works. On a recurrence, explain what the previous
checks missed before proposing another fix. Before desktop changes, also read
[DESIGN.md](DESIGN.md). Check [perception](docs/survival/perception.md)
before changing what either the player or the model can know.

## Evidence

For gameplay changes, keep a small real-model end-to-end slice on the critical
path unless the user rules out a run. Verify the ordinary control path and
natural transitions. Declare differences from it. A special prompt, fixture,
alternate driver or evaluator-assisted run cannot stand in for ordinary play.
Continuous input is not purposeful progress; smoothing alone is not natural aim.
Natural waits need no substitute motion. User-reported defects are ground truth.

Distinguish **implemented**, **tested** and **observed in ordinary play**.
Never report a recurring problem as fixed on the strength of a build, a
test count or a run that didn't exercise it.

Lead status with the observed gameplay outcome and what remains failed or
unproven. Reserve time for a representative run, inspection and user feedback.
Before model runs, continuation, review or artifact cleanup, read
[model-run and evidence rules](docs/development/model-runs.md).

## Documentation and privacy

- Write repository documentation in English.
- Before Markdown edits other than this file, apply `sepia`; for `README.md`,
  also apply `crafting-effective-readmes`. Local untracked Markdown is exempt.
- Before agent-instruction edits, apply `writing-for-agents`; `sepia` is not
  required for `AGENTS.md`. Before issue titles/descriptions, apply `sepia`.
- Load only the relevant topics. Before adding, moving or expanding docs, follow the
  [documentation maintenance rules](docs/development/documentation.md).
  Keep each fact once; split by reader task instead of growing monoliths.
- Keep README to purpose, prerequisites, installation, launch and guide links.
  Put walkthroughs and lifecycle/feature details in focused guides.
- Private plans, team/course details, credentials, worlds and raw run evidence
  stay locally excluded. Public docs must not expose or link private storage;
  local exclusions do not sanitize tracked files or archives.

## Tools and integration
Install the tools best suited to the task without asking; prefer local or
temporary installs. Report tracked dependency/configuration changes.
Make focused local commits at verified checkpoints and preserve unrelated work.
Push only on an explicit request to push or publish. Before committing,
integrating or pushing, read [publication rules](docs/development/publication.md).
