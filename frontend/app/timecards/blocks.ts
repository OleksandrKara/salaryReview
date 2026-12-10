import { type BlockView, TZ, hhmm, laToIso } from '../lib/timecards';

export type Row = {
  key: string;
  s: string;
  e: string;
  kind: string;
  label: string;
  client: string;
  scheduledS: string;
  scheduledE: string;
};

export function toRow(b: BlockView): Row {
  return {
    key: b.key,
    s: hhmm(b.start),
    e: hhmm(b.end),
    kind: b.kind,
    label: b.label ?? '',
    client: b.client ?? '',
    scheduledS: b.scheduledStart ? hhmm(b.scheduledStart) : '',
    scheduledE: b.scheduledEnd ? hhmm(b.scheduledEnd) : '',
  };
}

export const mins = (time: string) => {
  const [h, m] = time.split(':').map(Number);
  return h * 60 + m;
};

// An end of 00:00 means midnight at the end of the day.
export const endMins = (time: string) => (time === '00:00' ? 1440 : mins(time));

export const clock = (total: number) => {
  const m = Math.max(0, Math.min(1440, total)) % 1440;
  return `${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}`;
};

export const shift = (time: string, by: number, isEnd = false) => (time ? clock((isEnd ? endMins(time) : mins(time)) + by) : time);

export function nowMins(at: number): number {
  return mins(new Intl.DateTimeFormat('en-GB', { timeZone: TZ, hour: '2-digit', minute: '2-digit', hour12: false }).format(new Date(at)));
}

function nextDay(date: string): string {
  const [y, m, d] = date.split('-').map(Number);
  return new Date(Date.UTC(y, m - 1, d + 1)).toISOString().slice(0, 10);
}

export function toInput(date: string, r: Row) {
  return {
    key: r.key,
    start: laToIso(date, r.s),
    end: r.e === '00:00' ? laToIso(nextDay(date), r.e) : laToIso(date, r.e),
    label: r.label || null,
  };
}

export const byStart = (rows: Row[]) => [...rows].sort((a, b) => (a.s || '99').localeCompare(b.s || '99'));

export type RowProblem = 'tbErrTimes' | 'tbErrOrder' | 'tbErrOverlap' | 'tbErrFuture';

// latestEnd is set only for today: nobody can have worked later than now.
export function problems(rows: Row[], latestEnd: number | null): Map<string, RowProblem> {
  const out = new Map<string, RowProblem>();
  let prevEnd = -1;
  for (const r of byStart(rows)) {
    if (!r.s || !r.e) out.set(r.key, 'tbErrTimes');
    else if (endMins(r.e) <= mins(r.s)) out.set(r.key, 'tbErrOrder');
    else {
      if (mins(r.s) < prevEnd) out.set(r.key, 'tbErrOverlap');
      else if (latestEnd != null && endMins(r.e) > latestEnd) out.set(r.key, 'tbErrFuture');
      prevEnd = Math.max(prevEnd, endMins(r.e));
    }
  }
  return out;
}

export type Stretch = { from: number; to: number };

// Touching blocks are one stretch of work; the space between stretches is an unpaid pause.
export function stretches(rows: Row[]): Stretch[] {
  const out: Stretch[] = [];
  for (const r of byStart(rows)) {
    if (!r.s || !r.e || endMins(r.e) <= mins(r.s)) continue;
    const last = out[out.length - 1];
    if (last && mins(r.s) <= last.to) last.to = Math.max(last.to, endMins(r.e));
    else out.push({ from: mins(r.s), to: endMins(r.e) });
  }
  return out;
}

export const duration = (total: number) => `${Math.floor(total / 60)}:${String(total % 60).padStart(2, '0')}`;
