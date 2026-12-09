// Twilio bills a text in parts: 160 characters in the plain GSM alphabet, 70 as soon as one character is outside it
// (an emoji, a curly quote, a long dash). So the same words cost about twice as much with an emoji.
const GSM = '@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ'
  + ' !"#¤%&\'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà'
  + '^{}\\[~]|€';

export function needsUnicode(text: string): boolean {
  for (const ch of text) if (!GSM.includes(ch)) return true;
  return false;
}

export function smsParts(text: string): number {
  const length = [...text].length;
  if (length === 0) return 0;
  if (needsUnicode(text)) return length <= 70 ? 1 : Math.ceil(length / 67);
  return length <= 160 ? 1 : Math.ceil(length / 153);
}

/** The text without what is outside the GSM alphabet, to show what removing the emoji would save. */
export function withoutSpecialCharacters(text: string): string {
  return [...text].filter((ch) => GSM.includes(ch)).join('');
}

/** null when the text is plain; else the parts it costs now and the parts it would cost without the special characters. */
export function unicodeCost(text: string): { now: number; plain: number } | null {
  if (!needsUnicode(text)) return null;
  return { now: smsParts(text), plain: smsParts(withoutSpecialCharacters(text)) };
}
