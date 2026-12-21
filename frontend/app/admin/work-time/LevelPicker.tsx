'use client';

import { useState } from 'react';
import { useRouter } from 'next/navigation';
import { t } from '../../lib/i18n';
import type { Language } from '../../lib/types';

// The owner sets the level of one hourly master. The system never moves anyone by itself.
export default function LevelPicker({ providerId, level, language = null }: { providerId: number; level: number | null; language?: Language | null }) {
  const router = useRouter();
  const [value, setValue] = useState<string>(level == null ? '' : String(level));
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(false);

  async function change(next: string) {
    const prev = value;
    setValue(next);
    setBusy(true);
    setError(false);
    try {
      const res = await fetch('/api/owner/provider-level', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ providerId, level: next === '' ? null : Number(next) }),
      });
      if (!res.ok) throw new Error(String(res.status));
      router.refresh();
    } catch {
      setValue(prev);
      setError(true);
    } finally {
      setBusy(false);
    }
  }

  return (
    <label className="inline-flex items-center gap-2 text-sm text-zinc-700">
      <span>{t(language, 'grSetLevel')}</span>
      <select value={value} disabled={busy} onChange={(e) => change(e.target.value)} className="min-h-[40px] rounded-lg border border-zinc-300 bg-white px-2 py-1.5 text-sm text-zinc-900">
        <option value="">{t(language, 'grNone')}</option>
        {[1, 2, 3, 4, 5].map((n) => <option key={n} value={n}>{n}</option>)}
      </select>
      {error && <span className="text-xs text-rose-700" role="alert">!</span>}
    </label>
  );
}
