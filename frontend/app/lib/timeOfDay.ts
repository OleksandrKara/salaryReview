// US 12 hour time of day: the one form people see, while the code underneath keeps "HH:mm" (24 hour).

/** "13:05" -> "1:05 PM", "00:00" -> "12:00 AM". */
export function fmt12(hhmm24: string): string {
  const m = /^(\d{1,2}):(\d{2})$/.exec(hhmm24);
  if (!m) return hhmm24;
  const h = Number(m[1]) % 24;
  return `${h % 12 === 0 ? 12 : h % 12}:${m[2]} ${h < 12 ? 'AM' : 'PM'}`;
}

export function parts(value: string): { h12: number; mm: string; pm: boolean } | null {
  const m = /^(\d{1,2}):(\d{2})$/.exec(value);
  if (!m) return null;
  const h = Number(m[1]);
  if (h > 23) return null;
  return { h12: h % 12 === 0 ? 12 : h % 12, mm: m[2], pm: h >= 12 };
}

/** 12, "00", false -> "00:00"; 12, "00", true -> "12:00"; 1, "05", true -> "13:05". */
export function toValue(h12: number, mm: string, pm: boolean): string {
  const h = (h12 % 12) + (pm ? 12 : 0);
  return `${String(h).padStart(2, '0')}:${mm}`;
}

/**
 * What a person types into the time box: "9:30 am", "930a", "1:15pm", "9", "13:30". Returns "HH:mm" or null.
 * Without am/pm the hour keeps the period of `fallbackPm` (the value that was there), 13 to 23 are taken as 24 hour.
 */
export function parseTyped(text: string, fallbackPm: boolean): string | null {
  const m = /^(\d{1,2})(?:[:.]?(\d{2}))?\s*([ap])?\.?m?\.?$/.exec(text.trim().toLowerCase());
  if (!m) return null;
  const h = Number(m[1]);
  const mm = m[2] ?? '00';
  if (Number(mm) > 59 || h > 23) return null;
  if (m[3]) {
    if (h < 1 || h > 12) return null;
    return toValue(h, mm, m[3] === 'p');
  }
  if (h === 0 || h > 12) return `${String(h).padStart(2, '0')}:${mm}`;
  return toValue(h, mm, fallbackPm);
}
