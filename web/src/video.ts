type VideoState = "waiting" | "live" | "lost" | "ended";

// A native multipart <img> can retain the last JPEG after EOF. Read the
// authenticated parts so EOF or a hung capture cannot be labelled live.
async function readAgentFrames(run: string, signal: AbortSignal, frame: (parts: BlobPart[]) => void) {
  const response = await fetch(`/v1/survival-agent/video?run=${encodeURIComponent(run)}`, {
    credentials: "same-origin", mode: "same-origin", redirect: "error", cache: "no-store", signal,
  });
  const type = response.headers.get("Content-Type") ?? "";
  const boundary = /;\s*boundary=(?:"([^"]+)"|([^\s;]+))/i.exec(type);
  if (!response.ok || !response.body || !/^multipart\/x-mixed-replace\b/i.test(type) || !boundary)
    throw new Error("Agent video is unavailable.");
  const marker = `--${boundary[1] ?? boundary[2]}\r\n`;
  const reader = response.body.getReader();
  const header = new Uint8Array(1024), decoder = new TextDecoder();
  let headerBytes = 0, remaining = 0, parts: BlobPart[] = [];
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) throw new Error("The agent video stream closed.");
      let pos = 0;
      while (pos < value.length) {
        if (!remaining) {
          if (headerBytes === header.length) throw new Error("Unreadable agent video.");
          header[headerBytes++] = value[pos++]!;
          if (headerBytes < 4 || header[headerBytes - 4] !== 13 || header[headerBytes - 3] !== 10 ||
              header[headerBytes - 2] !== 13 || header[headerBytes - 1] !== 10) continue;
          const fields = decoder.decode(header.subarray(0, headerBytes)).replace(/^\r\n/, "");
          remaining = Number(/^Content-Length:[ \t]*(\d+)\r$/im.exec(fields)?.[1]);
          if (!fields.startsWith(marker) || !/^Content-Type:[ \t]*image\/jpeg\r$/im.test(fields) ||
              !(remaining > 0 && remaining <= 2_000_000)) throw new Error("Unreadable agent video.");
          headerBytes = 0;
        } else {
          const n = Math.min(remaining, value.length - pos);
          parts.push(value.subarray(pos, pos + n));
          pos += n;
          remaining -= n;
          if (!remaining) { frame(parts); parts = []; }
        }
      }
    }
  } finally { reader.releaseLock(); }
}

export class AgentVideo {
  run: string | null = null;
  state: VideoState = "waiting";
  reason = "";
  hasFrame = false;
  private controller: AbortController | null = null;
  private watchdog = 0;
  private frameUrl: string | null = null;

  constructor(private readonly image: HTMLImageElement, private readonly changed: () => void) {}

  setRun(run: string | null, retry = false) {
    if (run === this.run && !retry) return;
    this.clear(run !== this.run);
    this.run = run;
    this.state = "waiting";
    this.reason = "";
    if (!run) return;
    const controller = this.controller = new AbortController();
    let lastFrame = performance.now(), decoding = false;
    const fail = (why: string) => {
      if (this.controller !== controller) return;
      this.clear(false);
      this.state = "lost";
      this.reason = why;
      this.changed();
    };
    this.watchdog = window.setInterval(() => {
      if (performance.now() - lastFrame > 8000) fail("No fresh video frames received.");
    }, 1000);
    void readAgentFrames(run, controller.signal, parts => {
      // Drop frames instead of queueing old gameplay behind a slow decoder.
      if (this.controller !== controller || decoding) return;
      decoding = true;
      const url = URL.createObjectURL(new Blob(parts, { type: "image/jpeg" }));
      this.image.src = url;
      void this.image.decode().then(() => {
        if (this.controller !== controller) return;
        if (this.frameUrl) URL.revokeObjectURL(this.frameUrl);
        this.frameUrl = url;
        lastFrame = performance.now();
        this.hasFrame = true;
        if (this.state !== "live") {
          this.state = "live";
          this.image.hidden = false;
          this.changed();
        }
      }, () => fail("The video frame could not be displayed.")).finally(() => {
        decoding = false;
        if (this.frameUrl !== url) URL.revokeObjectURL(url);
      });
    }).catch(error => fail(error instanceof TypeError ? "Lost connection to agent video." : error.message));
  }

  finish(run: string) {
    if (this.run !== run || this.state === "ended") return;
    this.clear(false);
    this.state = "ended";
  }

  private clear(discard = true) {
    this.controller?.abort();
    this.controller = null;
    window.clearInterval(this.watchdog);
    if (discard) {
      this.hasFrame = false;
      this.image.hidden = true;
      this.image.removeAttribute("src");
      if (this.frameUrl) URL.revokeObjectURL(this.frameUrl);
      this.frameUrl = null;
    } else if (this.frameUrl) {
      this.image.src = this.frameUrl;
    }
  }
}
