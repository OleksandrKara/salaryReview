// Splits plain text into words and safe links (http, https, mailto). No imports, so node --test can load it.
export interface TextPart { text: string; href?: string }

const LINK = /(https?:\/\/[^\s<>"']+|www\.[^\s<>"']+\.[^\s<>"']+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})/gi;

export function linkify(text: string): TextPart[] {
  const parts: TextPart[] = [];
  let at = 0;
  for (const m of text.matchAll(LINK)) {
    let found = m[0];
    // Punctuation that closes the sentence, and a bracket that was opened before the link.
    while (/[.,;:!?)\]}]$/.test(found) && !(found.endsWith(')') && found.includes('('))) found = found.slice(0, -1);
    const start = m.index ?? 0;
    if (start > at) parts.push({ text: text.slice(at, start) });
    const href = /^https?:/i.test(found) ? found : /^www\./i.test(found) ? `https://${found}` : `mailto:${found}`;
    parts.push({ text: found, href });
    at = start + found.length;
  }
  if (at < text.length) parts.push({ text: text.slice(at) });
  return parts;
}
