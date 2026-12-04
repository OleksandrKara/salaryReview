import { day, usd } from '../../../lib/agreement';
import type { AgreementCourse } from '../../../lib/types';

/** What Schedule A of the agreement will say: the course as the website publishes it now, in the
 * website's own words. English on purpose, like the document the student gets. */
export default function ScheduleAPreview({ course, date }: { course: AgreementCourse; date: string }) {
  const list = (items: string[]) => (
    <ul className="list-disc space-y-1 pl-5">
      {items.map((item) => <li key={item}>{item}</li>)}
    </ul>
  );
  return (
    <details className="min-w-0 rounded-lg bg-white text-sm ring-1 ring-zinc-200" data-testid="agreement-schedule">
      <summary className="cursor-pointer px-3 py-2.5 font-medium text-zinc-800">
        Schedule A (from the website) <span className="font-normal text-zinc-500">· {day(date, 'en-US')}</span>
      </summary>
      <div className="flex max-h-96 flex-col gap-2 overflow-y-auto break-words border-t border-zinc-200 px-3 py-3 text-zinc-700">
        <dl className="grid grid-cols-[minmax(0,2fr)_minmax(0,3fr)] gap-x-3 gap-y-1">
          <dt className="text-zinc-500">Course</dt><dd>{course.name}</dd>
          <dt className="text-zinc-500">Format</dt><dd>{course.mode}</dd>
          <dt className="text-zinc-500">Duration</dt><dd>{course.duration}</dd>
          {course.classHours !== null && <><dt className="text-zinc-500">In-person class time</dt><dd>{course.classHours} hours</dd></>}
          <dt className="text-zinc-500">List price on the website</dt><dd>{course.price === null ? 'not listed' : usd(course.price)}</dd>
        </dl>
        {(course.days.length > 0 || course.program.length > 0) && <h4 className="font-semibold text-zinc-900">Program</h4>}
        {course.days.map((d) => (
          <div key={d.title}>
            <p className="font-medium">{d.title}</p>
            {list(d.points)}
          </div>
        ))}
        {course.program.length > 0 && list(course.program)}
        {course.kit.length > 0 && <><h4 className="font-semibold text-zinc-900">What is included</h4>{list(course.kit)}</>}
        {course.days.length === 0 && course.program.length === 0 && course.kit.length === 0 && (
          <p className="text-amber-800">The course page has no program or kit list, so Schedule A will not describe one.</p>
        )}
        <p className="text-xs text-zinc-500">
          Source: <a href={course.sourceUrl} target="_blank" rel="noreferrer" className="break-all underline">{course.sourceUrl}</a>
        </p>
      </div>
    </details>
  );
}
