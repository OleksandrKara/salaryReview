'use client';

import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { api } from '../../lib/api';
import EmailPreview from './EmailPreview';

/** A sent letter shown the way the client received it. */
export default function EmailLetterDialog({ conversationKey, id, subject, onClose }: {
  conversationKey: string;
  id: number;
  subject: string;
  onClose: () => void;
}) {
  const [html, setHtml] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);
  const close = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    const before = document.activeElement as HTMLElement | null;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    close.current?.focus();
    return () => { document.body.style.overflow = overflow; before?.focus?.(); };
  }, []);

  useEffect(() => {
    api.getEmailHtml(conversationKey, id).then((r) => setHtml(r.html)).catch(() => setFailed(true));
  }, [conversationKey, id]);

  return createPortal(
    <div className="fixed inset-0 z-[70] flex items-end justify-center bg-black/50 sm:items-center sm:p-4"
      onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div role="dialog" aria-modal="true" aria-label={`Letter: ${subject}`} data-testid="email-letter-dialog"
        onKeyDown={(e) => {
          if (e.key === 'Escape') { e.stopPropagation(); onClose(); }
          // Close is the only control, so focus stays on it.
          if (e.key === 'Tab') { e.preventDefault(); close.current?.focus(); }
        }}
        className="flex max-h-[92dvh] w-full flex-col rounded-t-2xl bg-white shadow-xl sm:max-w-2xl sm:rounded-2xl">
        <div className="flex shrink-0 items-start gap-3 border-b border-zinc-200 px-4 py-3">
          <p className="min-w-0 flex-1 break-words font-semibold">{subject}</p>
          <button ref={close} type="button" onClick={onClose} aria-label="Close"
            className="-my-1 -mr-2 flex h-11 w-11 shrink-0 items-center justify-center rounded-full text-xl text-zinc-500 hover:bg-zinc-100">×</button>
        </div>
        <div className="min-h-0 flex-1 overflow-y-auto overscroll-contain p-3 pb-[max(0.75rem,env(safe-area-inset-bottom))]">
          {html ? <EmailPreview html={html} title={subject} />
            : <p className="p-4 text-sm text-zinc-500">{failed ? 'The letter could not be loaded.' : 'Loading…'}</p>}
        </div>
      </div>
    </div>,
    document.body,
  );
}
