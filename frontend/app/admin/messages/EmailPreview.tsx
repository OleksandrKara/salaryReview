'use client';

import { useCallback, useEffect, useRef, useState } from 'react';

// The templates are 520-600px email tables; rendering them at this width and scaling down is what a phone mail app does.
const DESIGN_WIDTH = 640;

/** A letter exactly as designed, scaled to the space available. Scripts never run and links cannot be followed. */
export default function EmailPreview({ html, title }: { html: string; title: string }) {
  const box = useRef<HTMLDivElement>(null);
  const frame = useRef<HTMLIFrameElement>(null);
  const [width, setWidth] = useState(0);
  const [height, setHeight] = useState(480);
  const scale = width ? Math.min(1, width / DESIGN_WIDTH) : 1;
  const frameWidth = Math.max(width, scale < 1 ? DESIGN_WIDTH : width);

  const measure = useCallback(() => {
    const body = frame.current?.contentDocument?.body;
    if (body) setHeight(Math.max(120, body.scrollHeight));
  }, []);

  useEffect(() => {
    const el = box.current;
    if (!el) return;
    const observer = new ResizeObserver(([entry]) => setWidth(Math.floor(entry.contentRect.width)));
    observer.observe(el);
    return () => observer.disconnect();
  }, []);

  useEffect(() => { measure(); }, [frameWidth, measure]);

  return (
    <div ref={box} data-testid="email-preview" className="w-full min-w-0 overflow-hidden rounded-xl ring-1 ring-zinc-200" style={{ height: height * scale }}>
      <iframe
        ref={frame}
        title={title}
        // same-origin only so the height can be read; without allow-scripts nothing inside can run.
        sandbox="allow-same-origin"
        srcDoc={html}
        onLoad={() => { measure(); setTimeout(measure, 600); }}
        tabIndex={-1}
        scrolling="no"
        style={{ width: frameWidth || '100%', height, transform: `scale(${scale})`, transformOrigin: 'top left', border: 0, pointerEvents: 'none' }}
      />
    </div>
  );
}
