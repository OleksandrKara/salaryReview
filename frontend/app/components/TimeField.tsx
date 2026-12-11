'use client';

import { useState } from 'react';
import { fmt12, parseTyped, parts } from '../lib/timeOfDay';

// One time-of-day box for the whole app, always the US 12 hour form ("9:30 AM"), whatever the phone or browser locale does.
// Type "930a", "9:30 am", "1pm" or "13:30"; it is tidied up when you leave the box. The value outside stays "HH:mm" (24 hour).
const box = 'block min-h-[44px] w-full min-w-0 rounded-md border border-zinc-300 bg-white px-2 py-2 text-center text-base tabular-nums focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 disabled:opacity-40';

export default function TimeField({ value, onChange, label, className = '', disabled }: {
  value: string; onChange: (v: string) => void; label: string; className?: string; disabled?: boolean;
}) {
  const [draft, setDraft] = useState<string | null>(null);
  const [bad, setBad] = useState(false);
  const shown = draft ?? (value ? fmt12(value) : '');
  const commit = () => {
    if (draft == null) return;
    const text = draft.trim();
    if (text === '') { setDraft(null); setBad(false); return; }
    const next = parseTyped(text, parts(value)?.pm ?? false);
    if (next) { setBad(false); setDraft(null); if (next !== value) onChange(next); }
    else setBad(true);
  };
  return (
    <input
      type="text" inputMode="text" autoComplete="off" autoCapitalize="characters" spellCheck={false}
      aria-label={label} aria-invalid={bad} placeholder="9:00 AM" disabled={disabled}
      value={shown} className={`${box} ${bad ? 'border-red-500' : ''} ${className}`}
      onFocus={(e) => e.currentTarget.select()}
      onChange={(e) => setDraft(e.target.value)}
      onBlur={commit}
      onKeyDown={(e) => { if (e.key === 'Enter') { commit(); e.currentTarget.blur(); } }}
    />
  );
}
