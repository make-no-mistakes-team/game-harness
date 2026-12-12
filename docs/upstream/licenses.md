# Licensing and distribution evidence

Before distributing a build, check the files it contains. The notices below
cover third-party components. They do not assign a license to GameHarness.

## Web and desktop files

The [web entry point](../../web/src/main.ts) imports Nunito and Pixelify Sans
from Fontsource. Both fonts use the SIL Open Font License 1.1. Keep the
copyright notices and licenses with the fonts:

- [Nunito — The Nunito Project Authors](../../web/public/licenses/Nunito-LICENSE.txt)
- [Pixelify Sans — The Pixelify Sans Project Authors](../../web/public/licenses/Pixelify-Sans-LICENSE.txt)

The [Vite build](../../vite.config.ts) copies these files to
`dist/web/licenses/`. **Settings → About / licenses** links to both. When
updating either font, compare its tracked notice with the installed package's
`LICENSE` and check that the links still open in the distributed UI.

Those two files cover only the fonts. The [web client](../../web/src/api.ts)
also bundles Zod. Keep its [MIT notice](../../web/public/licenses/Zod-LICENSE.txt)
in the build and compare it with `node_modules/zod/LICENSE` on upgrades.
If you ship Electron, retain its `LICENSE` and `LICENSES.chromium.html`
from `node_modules/electron/dist/`.

## OMP packages and native libraries

The [pinned OMP packages](packages.md) carry MIT licenses for first-party
code. Preserve each package's `LICENSE` and `THIRD-PARTY-NOTICES.txt` in the
distribution, including those from the platform-specific native package.
The copyright lines differ: `pi-ai` and `pi-agent-core` name Mario Zechner,
Can Bölük and Stencil Labs, Inc.; `pi-catalog` and `pi-utils` name Can Bölük
and Stencil Labs, Inc.

The [upstream MIT license][mit] requires the copyright and permission notices
in copies or substantial portions. If you copy source directly, keep its
notices and record the original commit, source path, destination and changes.

The [aggregate notices][notices] span multiple OMP products and platforms.
Use them to check the actual files you ship:

| Component | What to check |
| --- | --- |
| Native `inferno` (CDDL-1.0) | If distributing covered executables, make the covered source available under the CDDL, include the license with that source and tell recipients how to obtain it. |
| [Silver](https://poppyworks.itch.io/silver) (CC BY 4.0) | OMP lists this as a native fallback font. If included, retain the attribution to Poppy Works and Wolfgang Wozniak, source and license, and indicate any changes. |
| `sharp` and `@img/sharp-libvips-*` | OMP lists `sharp` as Apache-2.0 and the libvips packages as LGPL-3.0-or-later. Neither appears in GameHarness's [lockfile](../../bun.lock). If bundling libvips, review source and relinking terms. |
| Build tools and vendored code | Distinguish Vite's `lightningcss` build dependency (MPL-2.0) from shipped code. Check source obligations for any covered files you distribute and retain applicable MIT/BSD notices. |

## Minecraft

The UI bundles its own [grain effect](../../web/src/grain.svg).
For item icons and inventory artwork, the [local server](../../src/server/game-art.ts)
reads textures from the user's installed Minecraft 1.21.4 client JAR at
runtime. If the JAR is missing, the server has no game artwork to serve.

Minecraft binaries, assets, and accounts remain governed by the
[Minecraft EULA](https://www.minecraft.net/en-us/eula) and
[usage guidelines](https://www.minecraft.net/en-us/usage-guidelines). Keep
game binaries and extracted artwork out of distributions unless authorized.
Never include account credentials.

This is an engineering distribution checklist, not legal advice.

[mit]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/LICENSE
[notices]: https://github.com/can1357/oh-my-pi/blob/2220e58146ebe31508e7a216242840d373e082d0/THIRD-PARTY-NOTICES.txt
