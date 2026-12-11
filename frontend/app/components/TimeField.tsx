'use client';

// One time-of-day control for the whole app: hour, minute and AM/PM, always in the US 12 hour form, whatever the phone or
// browser locale does with <input type="time"> (some show 24 hours). The value stays "HH:mm" (24 hour) for the code around it.
import { parts, toValue } from '../lib/timeOfDay';

const HOURS = Array.from({ length: 12 }, (_, i) => i + 1);
const MINUTES = Array.from({ length: 60 }, (_, i) => String(i).padStart(2, '0'));

const sel = 'min-h-[44px] min-w-0 appearance-none rounded-md border border-zinc-300 bg-white px-2 py-2 text-center text-base tabular-nums focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900 disabled:opacity-40';

export default function TimeField({ value, onChange, label, className = '', disabled }: {
  value: string; onChange: (v: string) => void; label: string; className?: string; disabled?: boolean;
}) {
  const p = parts(value);
  const set = (next: Partial<{ h12: number; mm: string; pm: boolean }>) => {
    const cur = p ?? { h12: 9, mm: '00', pm: false };
    const n = { ...cur, ...next };
    onChange(toValue(n.h12, n.mm, n.pm));
  };
  return (
    <div role="group" aria-label={label} className={`grid grid-cols-[minmax(0,1fr)_minmax(0,1fr)_minmax(0,1.1fr)] gap-1 ${className}`}>
      <select aria-label={`${label}, hour`} className={sel} disabled={disabled} value={p ? p.h12 : ''} onChange={(e) => set({ h12: Number(e.target.value) })}>
        {!p && <option value="" disabled>--</option>}
        {HOURS.map((h) => <option key={h} value={h}>{h}</option>)}
      </select>
      <select aria-label={`${label}, minutes`} className={sel} disabled={disabled} value={p ? p.mm : ''} onChange={(e) => set({ mm: e.target.value })}>
        {!p && <option value="" disabled>--</option>}
        {MINUTES.map((m) => <option key={m} value={m}>{m}</option>)}
      </select>
      <select aria-label={`${label}, AM or PM`} className={sel} disabled={disabled} value={p ? (p.pm ? 'PM' : 'AM') : ''} onChange={(e) => set({ pm: e.target.value === 'PM' })}>
        {!p && <option value="" disabled>--</option>}
        <option value="AM">AM</option>
        <option value="PM">PM</option>
      </select>
    </div>
  );
}
