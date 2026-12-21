import path from "node:path";

const NETWORK_ENVIRONMENT = [
  "HTTP_PROXY",
  "HTTPS_PROXY",
  "ALL_PROXY",
  "NO_PROXY",
  "http_proxy",
  "https_proxy",
  "all_proxy",
  "no_proxy",
  "NODE_EXTRA_CA_CERTS",
  "SSL_CERT_FILE",
  "SSL_CERT_DIR",
] as const;

/** Trusted OAuth needs the operator's network route, not their ambient API keys. */
export function authWorkerEnvironment(
  host: NodeJS.ProcessEnv,
  workerHome: string,
): Record<string, string> {
  if (!path.isAbsolute(workerHome)) throw new Error("OAuth helper home must be absolute");
  const environment: Record<string, string> = {
    LANG: "C.UTF-8",
    NODE_ENV: "production",
    HOME: workerHome,
  };
  for (const key of NETWORK_ENVIRONMENT) {
    const value = host[key];
    if (!value) continue;
    // The helper runs in its empty home. Resolve operator-supplied certificate
    // paths before changing cwd so relative paths retain their original meaning.
    environment[key] = key === "NODE_EXTRA_CA_CERTS" || key === "SSL_CERT_FILE"
      ? path.resolve(value)
      : key === "SSL_CERT_DIR"
        ? value.split(path.delimiter).map(directory => path.resolve(directory)).join(path.delimiter)
        : value;
  }
  return environment;
}
