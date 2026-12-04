// Pure rules of the enrollment agreement form. The backend (AgreementService) validates again;
// these only fill the form in and explain a mistake before anything is sent.

export interface AgreementDraft {
  studentName: string;
  studentEmail: string;
  certificateName: string;
  courseSlug: string;
  startDate: string;
  tuition: string;
  deposit: string;
  balanceDueDate: string;
}

export type AgreementErrorCode =
  | 'STUDENT_NAME' | 'STUDENT_EMAIL' | 'COURSE' | 'START_DATE' | 'TUITION' | 'DEPOSIT' | 'BALANCE_DUE_DATE';

/** "YYYY-MM-DD" moved by whole days, independent of the browser's time zone. */
export function addDays(day: string, days: number): string {
  const d = new Date(`${day}T00:00:00Z`);
  if (Number.isNaN(d.getTime())) return '';
  d.setUTCDate(d.getUTCDate() + days);
  return d.toISOString().slice(0, 10);
}

/** Start date minus 14 days, never earlier than today. */
export function defaultDueDate(start: string, today: string, daysBefore: number): string {
  const due = start ? addDays(start, -daysBefore) : '';
  if (!due) return '';
  return due < today ? today : due;
}

export function defaultDeposit(tuition: string, deposit: number): string {
  const price = Number(tuition);
  return String(tuition !== '' && Number.isFinite(price) && price < deposit ? price : deposit);
}

/** Tuition minus deposit, or null while the amounts do not make sense. */
export function balance(tuition: string, deposit: string): number | null {
  const t = Number(tuition);
  const d = Number(deposit);
  if (tuition.trim() === '' || deposit.trim() === '' || !Number.isFinite(t) || !Number.isFinite(d)) return null;
  const cents = Math.round(t * 100) - Math.round(d * 100);
  return cents < 0 || d < 0 ? null : cents / 100;
}

export function draftError(v: AgreementDraft, today: string): AgreementErrorCode | null {
  if (!v.studentName.trim()) return 'STUDENT_NAME';
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(v.studentEmail.trim())) return 'STUDENT_EMAIL';
  if (!v.courseSlug) return 'COURSE';
  if (!v.startDate || v.startDate <= today) return 'START_DATE';
  if (!(Number(v.tuition) > 0)) return 'TUITION';
  if (balance(v.tuition, v.deposit) === null) return 'DEPOSIT';
  if (!v.balanceDueDate || v.balanceDueDate < today || v.balanceDueDate > v.startDate) return 'BALANCE_DUE_DATE';
  return null;
}

/** The course list price offered as the tuition; empty when the website lists none. */
export function listPrice(price: number | null | undefined): string {
  return price == null ? '' : String(price);
}

export function usd(amount: number): string {
  return `$${amount.toLocaleString('en-US', { minimumFractionDigits: Number.isInteger(amount) ? 0 : 2, maximumFractionDigits: 2 })}`;
}

/** A calendar date shown as written, e.g. "Jan 15, 2027". */
export function day(value: string, locale: string): string {
  return new Date(`${value}T00:00:00Z`).toLocaleDateString(locale, { month: 'short', day: 'numeric', year: 'numeric', timeZone: 'UTC' });
}
