import { subjects } from "./strategy-policy.ts";

export type Topic = keyof typeof subjects;
export interface Reference {
  topic: Topic;
  url: string;
  revision?: number;
  excerpt?: string;
}

// The only variable outbound parameter is a public title chosen from the
// approved list. No hint, model text, coordinate or player ID enters the URL.
export async function reference(topic: Topic, cancel: AbortSignal): Promise<Reference> {
  if (!Object.hasOwn(subjects, topic)) throw new Error("Unrecognized reference");
  const title = subjects[topic];
  const query = new URL("https://minecraft.wiki/api.php");
  query.search = new URLSearchParams({
    action: "query",
    format: "json",
    formatversion: "2",
    prop: "extracts|info",
    explaintext: "1",
    titles: title,
    exchars: "1200",
  }).toString();
  const result: Reference = {
    topic,
    url: "https://minecraft.wiki/w/" + encodeURIComponent(title.replaceAll(" ", "_")),
  };
  const signal = AbortSignal.any([cancel, AbortSignal.timeout(6000)]);
  try {
    const response = await fetch(query, {
      signal,
      redirect: "error",
      credentials: "omit",
      headers: { accept: "application/json", "user-agent": "GameHarness/1.0 (Survival reference)" },
    });
    const reader = response.body?.getReader();
    if (!reader) return result;
    try {
      if (!response.ok) return result;
      let text = "",
        bytes = 0;
      const decoder = new TextDecoder();
      for (;;) {
        const part = await reader.read();
        if (part.done) break;
        bytes += part.value.byteLength;
        if (bytes > 65536) return result;
        text += decoder.decode(part.value, { stream: true });
      }
      const pages = JSON.parse(text + decoder.decode())?.query?.pages;
      const page = Array.isArray(pages) && pages.length === 1 ? pages[0] : null;
      if (
        page?.title === title &&
        typeof page.extract === "string" &&
        Number.isSafeInteger(page.lastrevid) &&
        !page.missing &&
        !page.redirect &&
        page.lastrevid > 0
      ) {
        result.revision = page.lastrevid;
        result.excerpt = page.extract.replace(/\s+/g, " ").trim().slice(0, 1000);
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
  } catch {
    /* Optional evidence remains unavailable. */
  }
  return result;
}
