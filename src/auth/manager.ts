import { createHash } from "node:crypto";
import { closeSync, constants, fstatSync, lstatSync, mkdtempSync, openSync, rmdirSync } from "node:fs";
import { chmod, lstat, mkdir, open } from "node:fs/promises";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import type { Subprocess } from "bun";
import {
  AuthStorage,
  resolveCredentialIdentityKey,
} from "@oh-my-pi/pi-ai/auth-storage";
import type {
  OAuthCredential,
  SessionRestrictionLease,
  StoredAuthCredential,
} from "@oh-my-pi/pi-ai/auth-storage";
import type { ApiKeyResolveContext, ResolvedApiKey } from "@oh-my-pi/pi-ai/auth-retry";
import { Agent } from "@oh-my-pi/pi-agent-core/agent";
import type { AgentTool, StreamFn } from "@oh-my-pi/pi-agent-core/types";
import { getSupportedStandardEfforts } from "@oh-my-pi/pi-catalog/model-thinking";
import type { Model } from "@oh-my-pi/pi-catalog/types";
import { getCodexAccountId, OPENAI_HEADERS } from "@oh-my-pi/pi-catalog/wire/codex";
import { untilAborted } from "@oh-my-pi/pi-utils";
import { setTransports } from "@oh-my-pi/pi-utils/logger";
import type { AuthState } from "../shared/auth-types.ts";
import type { ReasoningLevel } from "../shared/goals.ts";
import {
  AUTH_MESSAGE_LIMIT,
  authWorkerMessageSchema,
  validatedAuthUrl,
} from "./protocol.ts";
import type { AuthWorkerMessage } from "./protocol.ts";
import { authWorkerEnvironment } from "./network.ts";
import { discoverAccountModels, type AccountModel } from "./catalog.ts";
import { bindCompaction } from "./compaction.ts";
import { accountCodexStream, assertSingleDispatchEnvironment, singleDispatchCodexStream } from "./inference.ts";
import { assertPrivateTransport } from "./privacy.ts";
import type { InferenceSessionConsumer, SelectedAccountInferenceSession } from "./session.ts";

const PROVIDER = "openai-codex";
const LOGIN_FAILURE =
  "OpenAI authorization could not complete. Check connectivity and account permissions, then try again.";
// Upstream refresh errors can contain response bodies. Keep them out of both
// generic application logs and OMP's default home-directory file transport.
setTransports({ console: false, file: false });
// Keep the allocated inode live, so a replacement cannot reuse its identity.
// The worker has no persistent files. Only an empty, still-owned home may go.
function loginHome(directory: string) {
  const path = mkdtempSync(join(resolve(directory), "oauth-"));
  const fd = openSync(path, constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW);
  return {
    path,
    close() {
      try {
        const owned = fstatSync(fd, { bigint: true });
        const current = lstatSync(path, { bigint: true });
        if (current.isDirectory() && current.dev === owned.dev && current.ino === owned.ino)
          rmdirSync(path);
      } catch { /* Missing, displaced or nonempty. Never recurse into an OAuth home. */ }
      finally { closeSync(fd); }
    },
  };
}

type LoginJob = {
  id: string;
  mode: "browser" | "device";
  child: Subprocess<"pipe", "pipe", "ignore">;
  home: ReturnType<typeof loginHome>;
  cancelled: boolean;
  committing: boolean;
  done: Promise<void>;
};
type InferenceScope = {
  sessionId: string;
  restriction: SessionRestrictionLease;
  consumer: InferenceSessionConsumer;
  controller: AbortController;
  active: boolean;
  operations: Set<Promise<unknown>>;
  closing: Promise<void> | null;
};

async function privateFiles(directory: string): Promise<void> {
  const info = await lstat(directory);
  if (!info.isDirectory() || info.isSymbolicLink())
    throw new Error(
      "The authentication directory must be a private real directory",
    );
  await chmod(directory, 0o700);
  for (const name of [
    "gameharness.sqlite",
    "gameharness.sqlite-wal",
    "gameharness.sqlite-shm",
  ]) {
    const path = join(directory, name);
    const entry = await lstat(path).catch((error: unknown) => {
      if (
        error &&
        typeof error === "object" &&
        "code" in error &&
        error.code === "ENOENT"
      )
        return null;
      throw error;
    });
    if (!entry) continue;
    if (!entry.isFile() || entry.isSymbolicLink())
      throw new Error("Authentication storage contains an unsafe file");
    await chmod(path, 0o600);
  }
}

/** GameHarness-only subscription credentials; no OMP/Codex home or ambient-key imports. */
export class AuthManager {
  readonly #auth: AuthStorage;
  readonly #directory: string;
  readonly #onChange: () => void;
  readonly #singleInferenceDispatch: boolean;
  readonly #reasoning: ReasoningLevel | undefined;
  readonly #autoRefreshModels: boolean;
  #refreshTimer: ReturnType<typeof setTimeout> | null = null;
  #state: AuthState = {
    status: "signed_out",
    authenticated: false,
    provider: PROVIDER,
    account_label: null,
    models: [],
    login: null,
    error: null,
  };
  #selectedId: number | null = null;
  #models = new Map<string, AccountModel>();
  #job: LoginJob | null = null;
  #discovery: AbortController | null = null;
  #operations = new Set<Promise<unknown>>();
  #agents = new Map<Agent, SelectedAccountInferenceSession>();
  #sessions = new Set<InferenceScope>();
  #credentialEpoch = 0;
  #ending = false;
  #closed = false;
  #closing: Promise<void> | null = null;
  #signingOut: Promise<void> | null = null;

  private constructor(
    auth: AuthStorage,
    directory: string,
    onChange: () => void,
    singleInferenceDispatch: boolean,
    reasoning: ReasoningLevel | undefined,
    autoRefreshModels: boolean,
  ) {
    this.#auth = auth;
    this.#directory = directory;
    this.#onChange = onChange;
    this.#singleInferenceDispatch = singleInferenceDispatch;
    this.#reasoning = reasoning;
    this.#autoRefreshModels = autoRefreshModels;
  }

  static async create(
    dataDir: string,
    onChange: () => void,
    options: { singleInferenceDispatch?: boolean; reasoning?: ReasoningLevel; autoRefreshModels?: boolean } = {},
  ): Promise<AuthManager> {
    assertPrivateTransport();
    if (options.singleInferenceDispatch) assertSingleDispatchEnvironment();
    const directory = join(dataDir, "auth");
    await mkdir(directory, { recursive: true, mode: 0o700 });
    await privateFiles(directory);
    const dbPath = join(directory, "gameharness.sqlite");
    const file = await open(
      dbPath,
      constants.O_CREAT | constants.O_RDWR | constants.O_NOFOLLOW,
      0o600,
    );
    try {
      await file.chmod(0o600);
    } finally {
      await file.close();
    }
    const auth = await AuthStorage.create(dbPath, {
      configValueResolver: async (value) => value,
      sourceLabel: "GameHarness",
    });
    try {
      await auth.credentials.reload();
      await privateFiles(directory);
      const manager = new AuthManager(auth, directory, onChange,
        options.singleInferenceDispatch === true, options.reasoning, options.autoRefreshModels === true);
      const row = auth.credentials
        .list(PROVIDER)
        .filter(
          (
            entry,
          ): entry is StoredAuthCredential & { credential: OAuthCredential } =>
            entry.credential.type === "oauth",
        )
        .sort(
          (a, b) =>
            (b.credential.authorizedAt ?? 0) -
              (a.credential.authorizedAt ?? 0) || b.id - a.id,
        )[0];
      if (row) {
        manager.#select(row);
        // Existing app-owned human authorization can be refreshed at startup;
        // an empty store performs no provider request at all.
        void manager.refreshModels();
      }
      return manager;
    } catch {
      auth.close();
      throw new Error("GameHarness authentication storage could not be opened");
    }
  }

  snapshot(): AuthState {
    return structuredClone(this.#state);
  }

  async startLogin(mode: "browser" | "device"): Promise<AuthState> {
    this.#available();
    assertPrivateTransport();
    if (mode !== "browser" && mode !== "device")
      throw new Error("Choose browser or device login");
    if (this.#job) throw new Error("A login is already active");
    // SDK imports resolve os.homedir() before the worker's error handler runs.
    // Numeric Linux users may have no passwd entry. An empty per-login home
    // also keeps the SDK's own dotenv loader away from the user's profiles.
    // Allocate synchronously so another startLogin cannot interleave admission.
    const home = loginHome(this.#directory);
    let child: LoginJob["child"];
    try {
      child = Bun.spawn(
        [
          process.execPath,
          "--no-env-file",
          fileURLToPath(new URL("./worker.ts", import.meta.url)),
          mode,
        ],
        {
          stdin: "pipe",
          stdout: "pipe",
          stderr: "ignore",
          cwd: home.path,
          // Preserve the trusted network route, but never ambient provider keys,
          // home paths, dotenv settings, logging configuration or preload flags.
          // Disable the transpiler cache so the disposable home stays empty.
          env: { ...authWorkerEnvironment(process.env, home.path), BUN_RUNTIME_TRANSPILER_CACHE_PATH: "0" },
        },
      );
    } catch {
      home.close();
      throw new Error("The OpenAI authorization helper could not start. Try again.");
    }
    const job: LoginJob = {
      id: crypto.randomUUID(),
      mode,
      child,
      home,
      cancelled: false,
      committing: false,
      done: Promise.resolve(),
    };
    // A failed home allocation or spawn must leave the selected account's
    // in-flight discovery and its next refresh intact.
    this.#cancelDiscovery();
    this.#job = job;
    this.#state.status = "authorizing";
    this.#state.error = null;
    this.#state.login = {
      id: job.id,
      mode,
      url: null,
      instructions:
        mode === "browser"
          ? "Preparing browser authorization on callback port 1455…"
          : "Requesting a device authorization code…",
      prompt: null,
    };
    job.done = this.#track(this.#runLogin(job));
    this.#changed();
    return this.snapshot();
  }

  submitInput(loginId: string, value: string): void {
    this.#available();
    const job = this.#job;
    const prompt = this.#state.login?.prompt;
    if (
      !job ||
      job.id !== loginId ||
      job.cancelled ||
      job.committing ||
      !prompt
    )
      throw new Error("This login is not waiting for input");
    if (
      typeof value !== "string" ||
      Buffer.byteLength(value) > 8192 ||
      (!prompt.allow_empty && !value.trim())
    )
      throw new Error("Invalid login input");
    job.child.stdin.write(JSON.stringify({ type: "input", value }) + "\n");
    void Promise.resolve(job.child.stdin.flush()).catch(() => {
      job.child.kill("SIGKILL");
    });
    this.#state.login!.prompt = null;
    this.#changed();
  }

  async cancelLogin(loginId: string): Promise<void> {
    const job = this.#job;
    if (!job || job.id !== loginId)
      throw new Error("This login is no longer active");
    // Grant commit is the linearization point: it is not a cancellable login
    // after this point. Never report a persisted authorization as cancelled.
    if (job.committing) throw new Error("Authorization has already completed");
    job.cancelled = true;
    job.child.kill("SIGKILL");
    await job.done;
  }

  async logout(): Promise<void> {
    this.#available();
    const finished = Promise.withResolvers<void>();
    this.#signingOut = finished.promise;
    this.#ending = true;
    this.#credentialEpoch++;
    this.#cancelDiscovery();
    const sessions = this.#stopSessions();
    // Observe immediately while login cleanup runs, then join below.
    void sessions.catch(() => {});
    try {
      const job = this.#job;
      if (job) {
        job.cancelled = true;
        job.child.kill("SIGKILL");
        await job.done;
      }
      await sessions;
      await this.#settleOperations();
      await this.#auth.credentials.remove(PROVIDER);
      await this.#auth.credentials.reload();
      // remove() clears the cache even if SQLite rejects its soft-delete.
      // reload() reads active disk rows and propagates read errors: only an
      // empty reloaded provider can truthfully be reported as signed out.
      if (this.#auth.credentials.list(PROVIDER).length)
        throw new Error("Persisted authorization remains active");
      await privateFiles(this.#directory);
      this.#selectedId = null;
      this.#models.clear();
      this.#state = {
        status: "signed_out",
        authenticated: false,
        provider: PROVIDER,
        account_label: null,
        models: [],
        login: null,
        error: null,
      };
      this.#changed();
    } catch {
      this.#models.clear();
      this.#state.models = [];
      this.#state.status = "error";
      this.#state.login = null;
      this.#state.error =
        "Local sign-out could not finish. Stop the application and check authentication storage permissions.";
      this.#changed();
      throw new Error(this.#state.error);
    } finally {
      this.#ending = false;
      this.#signingOut = null;
      finished.resolve();
    }
  }

  async refreshModels(): Promise<void> {
    this.#available();
    if (this.#job)
      throw new Error(
        "Finish or cancel authorization before refreshing models",
      );
    this.#cancelDiscovery();
    const id = this.#selectedId;
    if (id === null) return;
    const controller = new AbortController();
    this.#discovery = controller;
    this.#credentialEpoch++;
    this.#state.status = "discovering";
    this.#state.error = null;
    this.#changed();
    await this.#track((async () => {
      await this.#stopSessions();
      if (this.#currentDiscovery(id, controller))
        await this.#discover(id, controller);
    })());
  }

  /** Own a selected-account grant without allocating an SDK Agent. */
  createInferenceSession(options: {
    modelId: string;
    consumer: InferenceSessionConsumer;
  }): SelectedAccountInferenceSession {
    this.#available();
    const accountModel = this.#models.get(options.modelId);
    const row = this.#auth.credentials
      .list(PROVIDER)
      .find((entry) => entry.id === this.#selectedId);
    if (!row || row.credential.type !== "oauth")
      throw new Error("Sign in to a GameHarness OpenAI account first");
    if (!accountModel || this.#state.status !== "ready")
      throw new Error(
        "Choose a supported model from the authenticated account’s current discovery result",
      );
    const { model, limits } = accountModel;
    const thinkingLevel = this.#reasoning === undefined ? undefined :
      getSupportedStandardEfforts(model).find(effort => effort === this.#reasoning);
    if (this.#reasoning !== undefined && thinkingLevel === undefined)
      throw new Error("Choose a reasoning level supported by the selected model or use Auto.");
    const identity = resolveCredentialIdentityKey(PROVIDER, row.credential);
    const accountId = row.credential.accountId ?? getCodexAccountId(row.credential.access);
    if (!identity)
      throw new Error("This OAuth account has no routable identity");
    const selectedModel = structuredClone(model);
    const sessionId = crypto.randomUUID();
    const restriction = this.#auth.sessions.restrict(PROVIDER, sessionId, [
      identity,
    ]);
    if (!this.#auth.sessions.pin(PROVIDER, sessionId, row.id)) {
      this.#auth.sessions.unrestrict(PROVIDER, sessionId, restriction);
      throw new Error("The selected OAuth account is unavailable");
    }
    const epoch = this.#credentialEpoch;
    const credentialId = row.id;
    const scope: InferenceScope = {
      sessionId,
      restriction,
      consumer: options.consumer,
      controller: new AbortController(),
      active: true,
      operations: new Set(),
      closing: null,
    };
    this.#sessions.add(scope);
    const assertCurrent = (requested: Model) => {
      this.#assertScope(epoch, credentialId, identity, scope);
      if (
        requested.provider !== model.provider ||
        requested.id !== model.id ||
        requested.api !== model.api ||
        requested.baseUrl !== model.baseUrl ||
        requested.requestModelId !== model.requestModelId ||
        requested.contextWindow !== limits.descriptor
      )
        throw new Error("This session is authorized only for its selected Codex model");
    };
    const stream = this.#singleInferenceDispatch ? singleDispatchCodexStream : accountCodexStream;
    const streamFn: StreamFn = (requested, context, settings) => {
      assertCurrent(requested);
      if (settings?.sessionId !== undefined && settings.sessionId !== sessionId)
        throw new Error("The inference session cannot be changed.");
      if (settings?.reasoning !== thinkingLevel || settings?.disableReasoning ||
          settings?.forceReasoningOff || settings?.minimizeEffort)
        throw new Error("The reasoning level cannot change during a model session.");
      if (typeof settings?.apiKey !== "function")
        throw new Error("The selected account resolver is required.");
      const fetch = settings.fetch ?? globalThis.fetch;
      return stream(model, context, {
        ...settings,
        fetch: (input, init) => {
          // A refresh can revoke the grant during request serialization.
          assertCurrent(requested);
          const headers = new Headers(init?.headers ?? (input instanceof Request ? input.headers : undefined));
          if (accountId && headers.get(OPENAI_HEADERS.ACCOUNT_ID) !== accountId)
            throw new Error("The selected OAuth account cannot authorize this request.");
          return fetch(input, init);
        },
      });
    };
    const session: SelectedAccountInferenceSession = Object.freeze({
      sessionId,
      model: selectedModel,
      contextLimits: limits,
      // Local binding for explicit recovery only. No raw identity or bearer
      // may enter a model request, public snapshot or gameplay decision.
      accountScope: createHash("sha256").update(JSON.stringify([PROVIDER, identity, accountId ?? ""])).digest("hex"),
      thinkingLevel,
      singleInferenceDispatch: this.#singleInferenceDispatch,
      streamFn,
      signal: scope.controller.signal,
      getApiKey: (requested: Model) => {
        assertCurrent(requested);
        const resolve = this.#auth.keys.resolver(PROVIDER, {
          sessionId,
          modelId: model.id,
          baseUrl: model.baseUrl,
        });
        return async (context: ApiKeyResolveContext): Promise<ResolvedApiKey> => {
          try {
            return await untilAborted(AbortSignal.any([
              scope.controller.signal,
              ...(context.signal ? [context.signal] : []),
            ]), () =>
              this.#track((async () => {
                assertCurrent(requested);
                // Cancellation ends only the wait, not refresh/persistence
                // ownership. The restriction stays installed until close joins.
                const key = await resolve({ ...context, signal: undefined });
                assertCurrent(requested);
                if (!key || typeof key === "string" ||
                    key.credentialId !== credentialId || !key.apiKey)
                  throw new Error("Credential unavailable");
                // Keep OAuthRequestIdentity and afterSiblingWait, not a DTO.
                return key;
              })(), scope),
            );
          } catch {
            // Never return undefined or expose provider/cancellation payloads.
            // Some transports use ambient keys when resolution returns no key.
            throw new Error(
              "The selected GameHarness OAuth account cannot authorize this request. Refresh models or sign in again.",
            );
          }
        };
      },
      cancel: () => this.#cancelSession(scope),
      close: () => this.#closeSession(scope),
    });
    if (accountId && this.#singleInferenceDispatch)
      bindCompaction(session, model, accountId, () => assertCurrent(selectedModel), operation => this.#track(operation, scope));
    return session;
  }

  async createAgent(options: {
    modelId: string;
    systemPrompt: string[];
    tools: AgentTool[];
  }): Promise<Agent> {
    let agent: Agent | undefined;
    // Allocation is synchronous: no revocation can interleave before `agent`
    // is assigned. Remote/asynchronous adapters must join late startup in drain.
    const session = this.createInferenceSession({
      modelId: options.modelId,
      consumer: {
        revoke: () => agent?.abort("GameHarness model agent released"),
        drain: async () => { await agent?.waitForIdle(); },
      },
    });
    try {
      agent = new Agent({
        sessionId: session.sessionId,
        initialState: {
          model: session.model,
          thinkingLevel: session.thinkingLevel,
          systemPrompt: [...options.systemPrompt],
          tools: [...options.tools],
          messages: [],
        },
        intentTracing: false,
        streamFn: session.streamFn,
        getApiKey: (requested) => session.getApiKey(requested),
      });
      this.#agents.set(agent, session);
      return agent;
    } catch {
      await session.close();
      throw new Error("The authenticated model agent could not be created");
    }
  }

  async releaseAgent(agent: Agent): Promise<void> {
    const session = this.#agents.get(agent);
    if (!session) return;
    await session.close();
    if (this.#agents.get(agent) === session) this.#agents.delete(agent);
  }

  /**
   * Fence new work and drain credential transactions before closing SQLite.
   * The shutdown owner must await this promise before exiting the process.
   */
  close(): Promise<void> {
    if (this.#closing) return this.#closing;
    // Install the join before abort signals/consumer revocation can reenter.
    const finished = Promise.withResolvers<void>();
    this.#closing = finished.promise;
    this.#closed = true;
    this.#credentialEpoch++;
    this.#cancelDiscovery();
    const sessions = this.#stopSessions();
    void sessions.catch(() => {});
    void this.#close(sessions).then(finished.resolve, finished.reject);
    return this.#closing;
  }

  async #close(sessions: Promise<void>): Promise<void> {
    if (this.#signingOut) await this.#signingOut;
    const job = this.#job;
    if (job) {
      job.cancelled = true;
      job.child.kill("SIGKILL");
      await job.done;
    }
    await sessions;
    await this.#settleOperations();
    this.#auth.close();
  }

  async #runLogin(job: LoginJob): Promise<void> {
    let grant: Extract<AuthWorkerMessage, { type: "grant" }>["grant"] | null =
      null;
    let failure: string | null = null;
    let terminal = false;
    let timedOut = false;
    const timeout = setTimeout(() => {
      timedOut = true;
      job.child.kill("SIGKILL");
    }, 15 * 60_000);
    try {
      const decoder = new TextDecoder();
      let buffer = "";
      let total = 0;
      for await (const chunk of job.child.stdout) {
        total += chunk.byteLength;
        if (total > 512 * 1024)
          throw new Error("Invalid OAuth helper protocol");
        buffer += decoder.decode(chunk, { stream: true });
        if (Buffer.byteLength(buffer) > AUTH_MESSAGE_LIMIT)
          throw new Error("Invalid OAuth helper protocol");
        let end: number;
        while ((end = buffer.indexOf("\n")) >= 0) {
          const line = buffer.slice(0, end);
          buffer = buffer.slice(end + 1);
          if (terminal) throw new Error("Invalid OAuth helper protocol");
          const message = authWorkerMessageSchema.parse(JSON.parse(line));
          if (message.type === "grant") {
            grant = message.grant;
            terminal = true;
          } else if (message.type === "error") {
            failure = message.message;
            terminal = true;
          } else if (
            this.#job === job &&
            !job.cancelled &&
            !this.#closed &&
            !this.#ending
          )
            this.#loginMessage(job, message);
        }
      }
      const exit = await job.child.exited;
      if (buffer.trim() || exit !== 0 || !grant)
        throw new Error("OAuth helper did not complete");
      if (this.#job !== job || job.cancelled || this.#closed || this.#ending)
        return;
      const credential: OAuthCredential = {
        type: "oauth",
        ...grant,
        authorizedAt: Date.now(),
      };
      const identity = resolveCredentialIdentityKey(PROVIDER, credential);
      if (!identity) throw new Error("OAuth identity missing");
      // Commit admission is no longer cancellable. Revoke and join the previous
      // account's consumers before replacing credentials; recheck shutdown
      // after that asynchronous drain. Only this owner may commit the grant.
      job.committing = true;
      this.#state.login = null;
      this.#credentialEpoch++;
      await this.#stopSessions();
      if (this.#closed || this.#ending) return;
      await this.#auth.credentials.upsert(PROVIDER, credential);
      await this.#auth.credentials.reload();
      await privateFiles(this.#directory);
      const row = this.#auth.credentials
        .list(PROVIDER)
        .find(
          (entry) =>
            entry.credential.type === "oauth" &&
            resolveCredentialIdentityKey(PROVIDER, entry.credential) ===
              identity,
        );
      if (!row) throw new Error("Committed OAuth identity missing");
      this.#select(row);
      this.#job = null;
      if (!this.#closed && !this.#ending) await this.refreshModels();
    } catch {
      if (this.#job === job) {
        this.#state.error =
          job.cancelled || this.#closed || this.#ending
            ? null
            : timedOut
              ? "Authorization timed out. Start a new login."
              : (failure ?? LOGIN_FAILURE);
      }
    } finally {
      clearTimeout(timeout);
      job.child.kill("SIGKILL");
      await job.child.exited;
      job.home.close();
      grant = null;
      if (this.#job === job) {
        this.#job = null;
        this.#state.login = null;
        this.#state.status =
          this.#selectedId !== null
            ? this.#models.size
              ? "ready"
              : "unavailable"
            : this.#state.error
              ? "error"
              : "signed_out";
        if (!this.#closed && !this.#ending) {
          this.#scheduleRefresh();
          this.#changed();
        }
      }
    }
  }

  #loginMessage(
    job: LoginJob,
    message: Extract<AuthWorkerMessage, { type: "auth" | "prompt" }>,
  ): void {
    const login = this.#state.login;
    if (!login || login.id !== job.id) return;
    if (message.type === "auth") {
      // Renderer and desktop deliberately open only provider HTTPS links.
      // The SDK's optional loopback shortcut is not an external browser URL.
      login.url = validatedAuthUrl(message.url, job.mode);
      login.instructions =
        message.instructions ??
        (job.mode === "browser"
          ? "Open this link on the backend machine and complete OpenAI sign-in. The callback uses localhost:1455."
          : "Complete OpenAI device authorization in your browser.");
    } else {
      login.prompt = {
        label: message.label,
        secret: message.secret,
        allow_empty: message.allow_empty,
      };
    }
    this.#changed();
  }

  async #discover(id: number, controller: AbortController): Promise<void> {
    let transient = true;
    let error =
      "Codex model discovery is unavailable. Check connectivity and refresh models.";
    const signal = AbortSignal.any([
      controller.signal,
      AbortSignal.timeout(30_000),
    ]);
    try {
      assertPrivateTransport();
      // Upstream has no public instance drain; a signal passed into accessById
      // would race its leased refresh and detach persistence from our drain.
      // Track the uncancelled public operation, then cancel only this wait.
      // The dependency retains its own bounded token-exchange timeout.
      const access = await untilAborted(signal, () =>
        this.#track(this.#auth.oauth.accessById(PROVIDER, id)),
      );
      signal.throwIfAborted();
      if (!access?.ok) {
        error =
          "The saved OAuth account cannot currently provide access. Sign in again or retry refresh.";
        throw new Error("OAuth access unavailable");
      }
      const result = await discoverAccountModels(access.accessToken, access.accountId, signal);
      signal.throwIfAborted();
      if (result?.rejectedStatus) {
        transient = false;
        error =
          result.rejectedStatus !== 401
            ? "OpenAI denied this account’s Codex model access. Check subscription and workspace permissions."
            : "OpenAI rejected this account’s credentials. Sign in again.";
        throw new Error("Codex discovery rejected");
      }
      if (!result) throw new Error("Codex discovery unavailable");
      const models = result.models;
      if (!models.size) {
        transient = false;
        error =
          "OpenAI returned no supported text/tool models for this account. Check account permissions or refresh later.";
        throw new Error("No supported Codex models");
      }
      transient = false;
      await privateFiles(this.#directory);
      if (!this.#currentDiscovery(id, controller)) return;
      this.#models = models;
      this.#state.models = [...this.#models.values()].map(({ model, limits }) => ({
        id: model.id,
        name: model.name,
        provider: PROVIDER,
        reasoning_levels: getSupportedStandardEfforts(model),
        input_modalities: [...model.input],
        capability_provenance: "discovered_sdk_descriptor_not_live_vision" as const,
        context_limits: limits,
        context_window: Number.isFinite(model.contextWindow)
          ? model.contextWindow
          : null,
      }));
      this.#state.status = "ready";
      this.#state.error = null;
    } catch {
      if (!this.#currentDiscovery(id, controller)) return;
      if (!transient || !this.#models.size) {
        this.#models.clear();
        this.#state.models = [];
        this.#state.status = "unavailable";
      } else {
        this.#state.status = "ready";
      }
      this.#state.error = error;
    } finally {
      if (this.#currentDiscovery(id, controller)) {
        this.#discovery = null;
        this.#scheduleRefresh(transient && !!this.#state.error);
        this.#changed();
      }
    }
  }

  #select(row: StoredAuthCredential): void {
    if (row.credential.type !== "oauth")
      throw new Error("OAuth credential required");
    this.#selectedId = row.id;
    this.#models.clear();
    this.#state.models = [];
    this.#state.authenticated = true;
    this.#state.account_label = (row.credential.email ?? "OpenAI account")
      .replace(/[\x00-\x1f\x7f]/g, "")
      .slice(0, 320);
    this.#state.error = null;
  }

  #currentDiscovery(id: number, controller: AbortController): boolean {
    return (
      !this.#closed &&
      !this.#ending &&
      this.#selectedId === id &&
      this.#discovery === controller &&
      !controller.signal.aborted
    );
  }
  #scheduleRefresh(retry = false): void {
    if (!this.#autoRefreshModels || this.#selectedId === null) return;
    // Rearm only after the previous request settles. Unlike an explicit
    // refresh, a catalog poll doesn't change the account epoch or interrupt
    // sessions: each grant remains scoped to its original model and row.
    const id = this.#selectedId;
    this.#refreshTimer = setTimeout(() => {
      this.#refreshTimer = null;
      const controller = new AbortController();
      this.#discovery = controller;
      void this.#track(this.#discover(id, controller));
    }, retry ? 60_000 : 5 * 60_000);
    this.#refreshTimer.unref();
  }

  #cancelDiscovery(): void {
    if (this.#refreshTimer) clearTimeout(this.#refreshTimer);
    this.#refreshTimer = null;
    this.#discovery?.abort();
    this.#discovery = null;
  }
  #available(): void {
    if (this.#closed || this.#ending)
      throw new Error("Authentication manager is closed or signing out");
  }
  #assertScope(epoch: number, id: number, identity: string, scope: InferenceScope): void {
    this.#available();
    if (
      !scope.active ||
      epoch !== this.#credentialEpoch ||
      this.#selectedId !== id ||
      !this.#auth.credentials
        .list(PROVIDER)
        .some((row) => row.id === id && row.credential.type === "oauth" &&
          resolveCredentialIdentityKey(PROVIDER, row.credential) === identity)
    )
      throw new Error("This session’s OAuth authorization is no longer active");
  }
  #changed(): void {
    try {
      this.#onChange();
    } catch {
      /* UI invalidation cannot affect credential ownership. */
    }
  }
  #track<T>(operation: Promise<T>, scope?: InferenceScope): Promise<T> {
    this.#operations.add(operation);
    scope?.operations.add(operation);
    const settled = () => {
      this.#operations.delete(operation);
      scope?.operations.delete(operation);
    };
    void operation.then(settled, settled);
    return operation;
  }
  async #settleOperations(): Promise<void> {
    while (this.#operations.size)
      await Promise.allSettled([...this.#operations]);
  }
  #cancelSession(scope: InferenceScope): void {
    if (!scope.active) return;
    scope.active = false;
    scope.controller.abort(new Error("GameHarness inference session revoked"));
    try {
      scope.consumer.revoke();
    } catch {
      // drain is still mandatory, and is the proof of consumer shutdown.
    }
  }

  #closeSession(scope: InferenceScope): Promise<void> {
    if (scope.closing) return scope.closing;
    // Defer the consumer call so closing is installed before adapter reentry.
    scope.closing = Promise.resolve().then(async () => {
      const results = await Promise.allSettled([
        Promise.resolve().then(() => scope.consumer.drain()),
        (async () => {
          while (scope.operations.size)
            await Promise.allSettled([...scope.operations]);
        })(),
      ]);
      if (results.some((result) => result.status === "rejected"))
        throw new Error("The inference session consumer could not be drained");
      this.#auth.sessions.unrestrict(PROVIDER, scope.sessionId, scope.restriction);
      this.#sessions.delete(scope);
      for (const [agent, session] of this.#agents)
        if (session.sessionId === scope.sessionId) this.#agents.delete(agent);
    });
    this.#cancelSession(scope);
    return scope.closing;
  }

  async #stopSessions(): Promise<void> {
    const scopes = [...this.#sessions];
    // Fence every owner synchronously before starting any asynchronous join.
    for (const scope of scopes) this.#cancelSession(scope);
    const results = await Promise.allSettled(scopes.map((scope) => this.#closeSession(scope)));
    if (results.some((result) => result.status === "rejected"))
      throw new Error("Inference session shutdown could not be confirmed");
  }
}
