'use client';

import { useSyncExternalStore } from 'react';
import type { Language } from '../lib/types';

// A light New Year mood for the owner and managers: a string of lights along the top edge, a little snow and a small tree.
// Everything is decoration only: it ignores the pointer, sits under dialogs, is off for people who ask their device for less
// motion, and anyone can turn it off with the snowflake button (remembered in this browser).
const SEASON_START = [12, 18]; // month, day, in Los Angeles time
const SEASON_END = [1, 6];
const STORAGE_KEY = 'holidayDecor';
const FLAKES = 26;

function inSeason(now: Date): boolean {
  const parts = new Intl.DateTimeFormat('en-US', { timeZone: 'America/Los_Angeles', month: 'numeric', day: 'numeric' }).formatToParts(now);
  const month = Number(parts.find((p) => p.type === 'month')?.value);
  const day = Number(parts.find((p) => p.type === 'day')?.value);
  const afterStart = month > SEASON_START[0] || (month === SEASON_START[0] && day >= SEASON_START[1]);
  const beforeEnd = month < SEASON_END[0] || (month === SEASON_END[0] && day <= SEASON_END[1]);
  return afterStart || beforeEnd;
}

const LIGHTS = (a: string, b: string, c: string) =>
  `<svg xmlns='http://www.w3.org/2000/svg' width='64' height='20' viewBox='0 0 64 20'>` +
  `<path d='M0 3 Q32 13 64 3' fill='none' stroke='%23587a58' stroke-width='1.2'/>` +
  `<circle cx='10' cy='7.4' r='3.2' fill='${a}'/><circle cx='32' cy='9.6' r='3.2' fill='${b}'/><circle cx='54' cy='7.4' r='3.2' fill='${c}'/></svg>`;
const enc = (svg: string) => `url("data:image/svg+xml,${svg.replace(/#/g, '%23')}")`;

const listeners = new Set<() => void>();
function subscribe(cb: () => void) {
  listeners.add(cb);
  window.addEventListener('storage', cb);
  return () => {
    listeners.delete(cb);
    window.removeEventListener('storage', cb);
  };
}
function readOn(): boolean {
  try {
    return window.localStorage.getItem(STORAGE_KEY) !== 'off';
  } catch {
    return true; // storage can be blocked: the decoration then stays on
  }
}
function writeOn(next: boolean) {
  try {
    window.localStorage.setItem(STORAGE_KEY, next ? 'on' : 'off');
  } catch {
    // not remembered, still works for this page
  }
  listeners.forEach((l) => l());
}
const noSubscribe = () => () => {};

export default function HolidayDecor({ language = null }: { language?: Language | null }) {
  // Both values only exist in the browser, so the server render shows nothing and the browser fills them in.
  const season = useSyncExternalStore(noSubscribe, () => inSeason(new Date()), () => false);
  const on = useSyncExternalStore(subscribe, readOn, () => true);

  if (!season) return null;
  const toggle = () => writeOn(!on);
  const label = language === 'RU' ? (on ? 'Выключить новогоднее оформление' : 'Включить новогоднее оформление') : on ? 'Turn off the holiday decoration' : 'Turn on the holiday decoration';

  return (
    <>
      {on && (
        <div className="holiday-decor" aria-hidden="true">
          <div className="holiday-lights holiday-lights-a" style={{ backgroundImage: enc(LIGHTS('#e0463c', '#f2b632', '#3fa66a')) }} />
          <div className="holiday-lights holiday-lights-b" style={{ backgroundImage: enc(LIGHTS('#f2b632', '#3b82c4', '#e0463c')) }} />
          {Array.from({ length: FLAKES }, (_, i) => (
            <span
              key={i}
              className="holiday-flake"
              style={{
                left: `${(i * 37 + 11) % 100}%`,
                width: `${3 + (i % 4) * 2}px`,
                height: `${3 + (i % 4) * 2}px`,
                animationDuration: `${11 + (i % 7) * 2.3}s`,
                animationDelay: `-${(i * 1.7) % 16}s`,
                ['--dx' as string]: `${((i % 5) - 2) * 18}px`,
              }}
            />
          ))}
          <svg className="holiday-tree" width="44" height="58" viewBox="0 0 44 58">
            <polygon points="22,4 34,24 10,24" fill="#2f7a4d" />
            <polygon points="22,14 38,38 6,38" fill="#3a8c5a" />
            <polygon points="22,26 41,52 3,52" fill="#2f7a4d" />
            <rect x="19" y="52" width="6" height="6" fill="#7a5233" />
            <polygon points="22,0 23.6,4 28,4 24.4,6.6 25.8,10.6 22,8 18.2,10.6 19.6,6.6 16,4 20.4,4" fill="#f2b632" />
            <circle cx="17" cy="30" r="2" fill="#e0463c" /><circle cx="27" cy="22" r="2" fill="#f2b632" />
            <circle cx="14" cy="44" r="2" fill="#3b82c4" /><circle cx="29" cy="42" r="2" fill="#e0463c" /><circle cx="22" cy="36" r="2" fill="#f2b632" />
          </svg>
        </div>
      )}
      <button type="button" onClick={toggle} aria-pressed={on} aria-label={label} title={label} className="holiday-toggle">
        <span aria-hidden="true">{on ? '❄' : '☃'}</span>
      </button>
    </>
  );
}
