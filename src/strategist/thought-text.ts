/** Treat provider prose as untrusted, including partial previews and historical events. */
export function displayThought(value: string): string {
  const text = value.trim().slice(0, 1200);
  // Withhold the whole line: a streamed credential can extend past a token boundary.
  if (/\b(?:bearer\s|authorization\s*:|(?:access[_ -]?token|refresh[_ -]?token|(?:typesafe_)?api[_ -]?key|device[_ -]?code|user[_ -]?code|password)\b|(?:sk-|ts_(?:live|test)_|eyJ)[\w-]+)/i.test(text) ||
      /(?:^|[\s"'`(=:])(?:\/(?:home|root|tmp|var|etc|opt|usr|run|Users|mnt|media)\/|[A-Za-z]:\\|~\/)/.test(text)) return "[redacted]";
  return text;
}
