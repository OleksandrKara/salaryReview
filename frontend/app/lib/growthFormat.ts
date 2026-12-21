import type { GrowthReq } from './types';
import { fmtMinutes } from './workTimeFormat';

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
