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
