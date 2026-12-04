/** Start dates of the Basic courses in 2027 (owner's schedule, 2026-12-04). Internal: for picking the start date of an agreement, never shown to clients. */
export const BASIC_COURSE_DATES_2027: { start: string; label: string }[] = [
  { start: '2027-01-25', label: 'Jan 25-30' },
  { start: '2027-02-22', label: 'Feb 22-27' },
  { start: '2027-03-08', label: 'Mar 8-13' },
  { start: '2027-04-26', label: 'Apr 26 - May 1' },
  { start: '2027-05-24', label: 'May 24-29' },
  { start: '2027-06-07', label: 'Jun 7-12' },
  { start: '2027-07-12', label: 'Jul 12-17' },
  { start: '2027-08-23', label: 'Aug 23-28' },
  { start: '2027-09-20', label: 'Sep 20-25' },
  { start: '2027-10-18', label: 'Oct 18-23' },
  { start: '2027-11-15', label: 'Nov 15-20' },
  { start: '2027-12-06', label: 'Dec 6-11' },
];

/** Basic course dates that are still ahead of {@code today} (YYYY-MM-DD), earliest first. */
export function upcomingBasicDates(today: string): { start: string; label: string }[] {
  return BASIC_COURSE_DATES_2027.filter((d) => d.start > today);
}

/** Only the Basic courses run on this schedule. */
export function isBasicCourse(courseName: string): boolean {
  return /\bbasic\b/i.test(courseName);
}
