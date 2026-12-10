'use client';

import { useState } from 'react';
import { linkify } from '../lib/linkify';

function Linked({ text }: { text: string }) {
  return (
    <>
      {linkify(text).map((p, i) => (p.href
        ? <a key={i} href={p.href} target="_blank" rel="noopener noreferrer" className="font-medium !text-sky-800 underline">{p.text}</a>
        : p.text))}
    </>
  );
}

/** The words of an email as plain text: links work, quoted history stays folded until asked for. */
export default function EmailText({ body, quoted, className = '' }: { body: string; quoted?: string | null; className?: string }) {
  const [open, setOpen] = useState(false);
  return (
    <div className="min-w-0">
      <p data-testid="email-text" className={`whitespace-pre-wrap [overflow-wrap:anywhere] ${className}`}><Linked text={body} /></p>
      {quoted && (
        <>
          <button type="button" data-testid="email-quoted-toggle" aria-expanded={open} onClick={() => setOpen((v) => !v)}
            className="mt-1 inline-flex min-h-10 items-center text-xs font-semibold text-zinc-700 underline sm:min-h-6">
            {open ? 'Hide quoted text' : 'Show quoted text'}
          </button>
          {open && (
            <p data-testid="email-quoted" className="max-h-72 overflow-y-auto whitespace-pre-wrap border-l-2 border-zinc-300 pl-2 text-xs text-zinc-600 [overflow-wrap:anywhere]">
              <Linked text={quoted} />
            </p>
          )}
        </>
      )}
    </div>
  );
}
