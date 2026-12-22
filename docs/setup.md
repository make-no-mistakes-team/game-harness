# Install and launch

Use the desktop launcher for the first setup, even if you plan to play from
the terminal. It records your Minecraft EULA consent and prepares the local
server. Opening GameHarness alone starts neither a game nor a model run.

## Prerequisites

Build and run as your regular user in a private, writable checkout.

Install [Bun](https://bun.sh/) **1.4.4+**, [Node.js](https://nodejs.org/)
**24+**, and a **Java 21 JDK**. Set `JAVA_HOME` to the JDK directory and put
`$JAVA_HOME/bin` first on `PATH`. Java launches the client bootstrap from
source, so keep the JDK installed for play.

### macOS

Run Electron, Bun and Java directly on the Mac. Install the Xcode Command
Line Tools for `/usr/bin/python3`. With Homebrew, install the remaining
tools and select JDK 21 in the terminal you use to build and launch.

```sh
brew install openjdk@21 coreutils ffmpeg
export JAVA_HOME="$(brew --prefix openjdk@21)/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
```

Use the same architecture for Bun and the JDK. The desktop looks in
`/opt/homebrew/bin` and `/usr/local/bin` for `gdu`, `gcp` and FFmpeg.
The mod renders to a hidden game window. Recording needs `libx264` and
the preview needs `mjpeg` and `mpjpeg`. You can leave Screen Recording
permission off. [Build and prepare Minecraft](#build-and-prepare-minecraft).

### Linux x64 with glibc

- Install `curl`, `unzip`, GNU coreutils (`sha256sum`, `du`, `cp`), and
  `flock` from util-linux. The [Gradle wrapper](../mod/gradlew) downloads
  and checks Gradle on first build. You don't need a system Gradle install.
- Install `Xvfb`, `xvfb-run`, `xauth`, and FFmpeg (6.1+ recommended).
  Recording needs `x11grab` and `libx264`; live video uses `mjpeg` and
  `mpjpeg`. The desktop looks for these programs in `/usr/bin:/bin`.
- The Launcher helper requires `/usr/bin/python3`. If the Launcher uses
  Linux Secret Service, install `python3-dbus` and unlock your keyring.

For example, on Ubuntu 24.04 Desktop, install the system packages below.
Install Bun and Node.js separately.

```sh
sudo apt-get update
sudo apt-get install --yes openjdk-21-jdk curl unzip coreutils util-linux \
  ffmpeg xvfb xauth python3-dbus libgl1-mesa-dri libgtk-3-0t64 libnss3 libasound2t64
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
```

On Fedora, install the JDK, Bun, Node.js, and a full FFmpeg build separately.
If `ffmpeg-free` lacks `libx264`, see
[RPM Fusion's multimedia instructions](https://rpmfusion.org/Howto/Multimedia)
and review the repository terms before enabling it.

```sh
sudo dnf install python3 python3-dbus curl unzip coreutils util-linux \
  gtk3 nss alsa-lib libXScrnSaver mesa-dri-drivers xorg-x11-server-Xvfb xorg-x11-xauth
```

Keep your session's `DISPLAY`, `XAUTHORITY`, and `XDG_RUNTIME_DIR` settings
for Electron and the Launcher. Each game runs on a separate Xvfb display
with its own X authority file. Minecraft still needs working OpenGL there,
for example through Mesa. Never point the recorder at your desktop.

## Build and prepare Minecraft

Sign in to the official Minecraft Launcher with an account that has Java
Edition access. Launch vanilla **1.21.4** once, reach the main menu, then quit the
game. GameHarness expects the version JAR and JSON under
the Launcher's `versions/1.21.4/` directory, alongside its installed libraries
and assets. The game directory is `~/Library/Application Support/minecraft`
on macOS and `~/.minecraft` on Linux.
It uses separate game settings and worlds.

Run these commands from the repository root. Check that `java` and `javac`
both report 21. The first install and build need network access.

```sh
bun --version && node --version && java -version && javac -version
bun install --frozen-lockfile
node node_modules/electron/install.js
bun run build
```

Use the committed lockfile and keep the SDK privacy patch in `patches/`.
The Node command installs the pinned Electron binary ahead of first launch.
`bun run build` builds the Fabric client mod and the desktop UI.
`bun run build:agent` alone leaves out `dist/web/`.

### Share setup with the terminal

By default, Electron stores consent and provider credentials in its
`userData/runtime` directory. The CLI defaults to `local/runtime/` in the
checkout. To use both, choose one absolute `GAMEHARNESS_DATA_DIR` **before**
accepting the EULA or connecting a provider. For a fresh checkout, use the
CLI default for both:

```sh
export GAMEHARNESS_DATA_DIR="$PWD/local/runtime"
bun run start
```

Repeat the export from the repository root in new shells. `bun run start`
opens the existing build. After changing the mod or UI, `bun run dev`
rebuilds both and opens the desktop once; it doesn't run a Vite dev server.

### Prepare the server

1. Open **Settings → Minecraft**. Read the
   [Minecraft EULA](https://www.minecraft.net/en-us/eula). If you agree,
   check the box and choose **Accept and prepare**.
2. Wait for **Preparing…** to finish without an error. Consent is saved
   before the download completes. A check beside **Minecraft EULA consent**
   alone doesn't mean the server is ready.
3. Resolve any missing checks, then choose **Check again**. The launcher
   caches tool, mod, and client checks for up to 30 seconds. Restart it
   after changing environment variables.

The desktop verifies the vanilla server JAR and downloads it if missing,
both during preparation and at run start. `play:agent` and `diagnose:pool`
require existing consent and a readable JAR. Both accept consent from the
configured directory or `local/runtime/`. The JAR always lives under
`local/runtime/minecraft/` in this checkout, even with a custom data directory.

Readiness checks the installed version files. On macOS it also checks
for `launcher_accounts.json`. Neither check verifies a session. At client
launch, GameHarness checks the selected Launcher account against Minecraft
Services online. It also needs access to Fabric downloads for uncached
dependencies. **Player only** skips model login, not Minecraft verification.
To start and stop your first run, follow [Play Survival](survival/play.md).

## Connect a model provider

For **With model**, open **Settings → OpenAI** while idle. Choose
**Connect in browser** on the launcher machine or **Use device code**.
Complete authorization and wait for model discovery. If the CLI can't find
the account, check the [shared data directory](#share-setup-with-the-terminal)
before signing in again. See [providers](reference/providers.md) for the
optional Jev key, network settings, and usage accounting.

## Local failures and private data

- **Server preparation failed:** Check disk space and access to Mojang's
  download service, then select **Prepare server again**. The server cache
  directory must be owned by you, private, and free of symlinks. Preparation
  refuses to overwrite an existing invalid JAR.
- **Launcher session unavailable:** Sign in again, launch 1.21.4, and check
  access to Minecraft Services. The credential helper reads the active
  Launcher account or its unlocked Secret Service entry. Never run
  `launcher-auth.py` by hand or log its output: it sends credentials over
  a private pipe.
- **Unsupported Java proxy:** Use an `http://host:port` proxy URL without
  credentials, even for `HTTPS_PROXY`. Keep `localhost,127.0.0.1,::1` in
  `NO_PROXY`; the Java client rejects CIDR ranges and host:port entries.
- **Display refused on Linux:** Some `xvfb-run` versions omit the server's `-auth`
  argument. Use the desktop launcher, which supplies it explicitly. Don't
  bypass display checks or disable X access control.
- **Electron sandbox error:** Ask your administrator to configure Chromium
  sandboxing under your distribution's user namespace policy. Never use
  `--no-sandbox`, run Electron as root, or make a `node_modules` binary setuid root.

`GAMEHARNESS_DATA_DIR` doesn't relocate worlds, recordings, or run locks.
Keep the checkout's `local/` tree and the application data directory private.
Close the app and stop runs before backing up SQLite databases and their
sidecars. See [security](reference/security.md) before sharing diagnostics.
