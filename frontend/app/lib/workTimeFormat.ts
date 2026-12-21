// Shared formatting for the work-time pages.
export function fmtMinutes(min: number | null | undefined, h = 'h', m = 'min'): string {
  if (min == null) return '-';
  const r = Math.round(min);
  if (r < 60) return `${r} ${m}`;
  const hh = Math.floor(r / 60);
  const mm = r % 60;
  return mm === 0 ? `${hh} ${h}` : `${hh} ${h} ${mm} ${m}`;
}

export type Tone = 'good' | 'ok' | 'high' | 'none';

// Minutes before the first or after the last client: up to the goal is good, a little over is fine, well over is high.
export function toneFor(value: number | null | undefined, target: number): Tone {
  if (value == null) return 'none';
  if (value <= target) return 'good';
  if (value <= target * 1.5) return 'ok';
  return 'high';
}

export const toneText: Record<Tone, string> = {
  good: 'text-emerald-700',
  ok: 'text-amber-700',
  high: 'text-rose-700',
  none: 'text-zinc-400',
};

export const toneBar: Record<Tone, string> = {
  good: 'bg-emerald-500',
  ok: 'bg-amber-500',
  high: 'bg-rose-500',
  none: 'bg-zinc-300',
};
