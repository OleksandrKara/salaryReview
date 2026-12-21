import type { GrowthReq } from './types';
import { fmtMinutes } from './workTimeFormat';
import { t, tf } from './i18n';
import type { Language } from './types';

export type ReqUnit = 'min' | 'per100' | 'count';

export function unitOf(key: GrowthReq['key']): ReqUnit {
  return key === 'FIXES' ? 'per100' : key === 'REDOS' ? 'count' : 'min';
}

// A requirement value as text: minutes as "1 h 50 min", the rest as plain numbers.
export function fmtReq(key: GrowthReq['key'], v: number | null, h: string, m: string): string {
  if (v == null) return '-';
  return unitOf(key) === 'min' ? fmtMinutes(v, h, m) : String(Number.isInteger(v) ? v : v.toFixed(1));
}

// How full the progress bar is: 100 when the limit is met, less the further she is over it.
export function progress(r: GrowthReq): number {
  if (r.actual == null) return 0;
  if (r.actual <= r.limit) return 100;
  return Math.max(8, Math.round((r.limit / r.actual) * 100));
}

// What is still missing, in words: "7 min faster needed", "2 fewer per 100 needed".
export function gapText(r: GrowthReq, language: Language | null): string {
  if (r.actual == null) return '';
  const diff = r.actual - r.limit;
  const unit = unitOf(r.key);
  if (unit === 'min') return tf(language, 'grGapMin', { d: fmtMinutes(Math.ceil(diff), t(language, 'wtHours'), t(language, 'wtMin')) });
  const d = unit === 'per100' ? (Math.round(diff * 10) / 10).toString() : String(Math.ceil(diff));
  return tf(language, unit === 'per100' ? 'grGapPer100' : 'grGapCount', { d });
}
