'use client';

import { useEffect, useMemo, useState } from 'react';
import { extensionOf, fileProgress, formatSize, isPicture, kindLabel, type FileItem } from '../lib/attachments';

// One look for files on texts and emails: pictures as thumbnails that open the image viewer, everything else as cards.

const KIND_COLOR: Record<string, string> = {
  PDF: 'bg-red-700', DOC: 'bg-blue-700', XLS: 'bg-green-800', PPT: 'bg-orange-700', ZIP: 'bg-amber-800',
};

const ACTION = 'inline-flex min-h-10 items-center rounded-full bg-white px-3 text-xs font-semibold !text-zinc-800 ring-1 ring-zinc-300 hover:bg-zinc-100 sm:min-h-8';

function KindIcon({ label, dangerous }: { label: string; dangerous?: boolean }) {
  return (
    <span aria-hidden className={`flex h-10 w-9 shrink-0 items-center justify-center rounded-md text-[10px] font-bold text-white ${dangerous ? 'bg-amber-700' : KIND_COLOR[label] ?? 'bg-zinc-600'}`}>
      {dangerous ? '!' : label}
    </span>
  );
}

function FileCard({ file }: { file: FileItem }) {
  const [armed, setArmed] = useState(false);
  const label = kindLabel(file.name, file.contentType);
  const download = `${file.url}?download=1`;
  return (
    <li data-testid="attachment-card" data-dangerous={file.dangerous || undefined}
      className={`min-w-0 rounded-lg px-2 py-2 text-zinc-900 ring-1 ${file.dangerous ? 'bg-amber-50 ring-amber-400' : 'bg-white ring-zinc-300'}`}>
      <div className="flex min-w-0 items-center gap-2">
        <KindIcon label={label} dangerous={file.dangerous} />
        <div className="min-w-0 flex-1">
          <p className="text-sm font-medium leading-snug [overflow-wrap:anywhere]">{file.name}</p>
          <p className="text-xs text-zinc-600">{[file.dangerous ? extensionOf(file.name).toUpperCase() : label, file.size != null ? formatSize(file.size) : null].filter(Boolean).join(' · ')}</p>
        </div>
      </div>
      {file.dangerous && (
        <p className="mt-1 text-xs font-medium text-amber-900">This type of file can harm your computer. Download it only if you expected it.</p>
      )}
      <div className="mt-1.5 flex flex-wrap gap-2">
        {label === 'PDF' && !file.dangerous && <a href={file.url} target="_blank" rel="noopener noreferrer" className={ACTION}>Open</a>}
        {file.dangerous && !armed
          ? <button type="button" data-testid="attachment-arm" onClick={() => setArmed(true)} className={ACTION}>Download anyway…</button>
          : <a href={download} download={file.name} data-testid="attachment-download" className={ACTION}>{file.dangerous ? 'Yes, download' : 'Download'}</a>}
      </div>
    </li>
  );
}

export function AttachmentList({ items, onOpenImage, className = '' }: { items: FileItem[]; onOpenImage: (url: string) => void; className?: string }) {
  if (items.length === 0) return null;
  const pictures = items.filter((f) => !f.dangerous && isPicture(f.contentType));
  const others = items.filter((f) => !pictures.includes(f));
  return (
    <div data-testid="attachment-list" className={`flex min-w-0 flex-col gap-1.5 ${className}`}>
      {pictures.length > 0 && (
        <div className={`grid min-w-0 gap-1 ${pictures.length > 1 ? 'w-64 max-w-full grid-cols-2' : 'grid-cols-1'}`}>
          {pictures.map((f) => (
            <button key={f.key} type="button" data-testid="attachment-image" onClick={() => onOpenImage(f.url)} aria-label={`Open ${f.name}`}
              className="block min-h-10 min-w-10 max-w-full overflow-hidden rounded-lg bg-zinc-100 ring-1 ring-black/10 focus:outline-none focus-visible:ring-2 focus-visible:ring-zinc-900">
              {/* eslint-disable-next-line @next/next/no-img-element -- our own authenticated or token URLs; the optimizer cannot fetch them. */}
              <img src={f.url} alt={f.name} loading="lazy" className={pictures.length > 1 ? 'h-28 w-full object-cover' : 'max-h-56 w-full max-w-[16rem] object-cover'} />
            </button>
          ))}
        </div>
      )}
      {others.length > 0 && (
        <ul className="flex w-72 max-w-full flex-col gap-1.5">
          {others.map((f) => <FileCard key={f.key} file={f} />)}
        </ul>
      )}
    </div>
  );
}

/** Files waiting to be sent: name, size, remove, and how far the upload is. */
export function StagedFiles({ files, progress, onRemove, row = false }: {
  files: File[]; progress?: number | null; onRemove?: (index: number) => void;
  /** One line that scrolls sideways, for the pinned composer bar where height is scarce. */
  row?: boolean;
}) {
  const previews = useMemo(() => files.map((f) => (isPicture(f.type) ? URL.createObjectURL(f) : null)), [files]);
  useEffect(() => () => previews.forEach((u) => { if (u) URL.revokeObjectURL(u); }), [previews]);
  if (files.length === 0) return null;
  const parts = progress == null ? null : fileProgress(files.map((f) => f.size), progress);
  return (
    <ul data-testid="staged-files" className={`flex min-w-0 gap-1.5 ${row ? 'overflow-x-auto' : 'flex-wrap'}`}>
      {files.map((f, i) => (
        <li key={`${f.name}-${f.size}`} data-testid="staged-file" className={`relative flex min-w-0 items-center gap-2 overflow-hidden rounded-lg border border-zinc-300 bg-white p-1 text-zinc-900 ${row ? 'w-52 shrink-0' : 'w-full min-[420px]:w-56'}`}>
          {previews[i]
            // eslint-disable-next-line @next/next/no-img-element -- a local blob: URL.
            ? <img src={previews[i]!} alt="" className="h-10 w-9 shrink-0 rounded-md object-cover" />
            : <KindIcon label={kindLabel(f.name, f.type)} />}
          <span className="min-w-0 flex-1">
            <span className="block truncate text-xs font-medium" title={f.name}>{f.name}</span>
            <span className="block text-[11px] text-zinc-600">{formatSize(f.size)}{parts ? ` · ${Math.round(parts[i] * 100)}%` : ''}</span>
          </span>
          {onRemove && (
            <button type="button" data-testid="staged-file-remove" onClick={() => onRemove(i)} aria-label={`Remove ${f.name}`}
              className="flex h-10 w-10 shrink-0 items-center justify-center rounded-full text-xl leading-none text-zinc-600 hover:bg-zinc-100">×</button>
          )}
          {parts && (
            <span role="progressbar" aria-label={`Uploading ${f.name}`} aria-valuenow={Math.round(parts[i] * 100)} aria-valuemin={0} aria-valuemax={100}
              className="absolute bottom-0 left-0 h-1 bg-sky-600" style={{ width: `${parts[i] * 100}%` }} />
          )}
        </li>
      ))}
    </ul>
  );
}

export function PaperclipIcon({ size = 19 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden className="shrink-0">
      <path d="m21.44 11.05-9.19 9.19a6 6 0 0 1-8.49-8.49l9.19-9.19a4 4 0 0 1 5.66 5.66l-9.2 9.19a2 2 0 0 1-2.83-2.83l8.49-8.48" />
    </svg>
  );
}

/** The "Attach files" button of an email, in the ordinary composer and in the template window. */
export function AttachButton({ onPick }: { onPick: (files: File[]) => void }) {
  return (
    <label className="inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-full px-3 text-sm font-medium text-zinc-700 ring-1 ring-zinc-300 focus-within:ring-2 focus-within:ring-sky-600 hover:bg-zinc-100 sm:min-h-9">
      <PaperclipIcon size={16} />
      <span>Attach</span>
      <input type="file" multiple data-testid="email-attach-input" aria-label="Attach files" className="sr-only"
        onChange={(e) => { onPick(Array.from(e.target.files ?? [])); e.target.value = ''; }} />
    </label>
  );
}
