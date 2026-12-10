// Files on messages (texts and emails): limits, names and how to show them. No imports, so node --test can load it.
// The limits mirror the backend's AttachmentPolicy, which is the one that enforces them.

export const MAX_FILE_BYTES = 10 * 1024 * 1024;
export const MAX_TOTAL_BYTES = 15 * 1024 * 1024;
export const MAX_FILES = 10;

const DANGEROUS = new Set(('ade adp apk app appx bat chm cmd com cpl deb dll dmg docm exe hta htm html img inf ins iso isp jar js jse '
  + 'lib lnk mht mhtml mjs mde msc msi msix msp mst nsh pif pkg pptm ps1 ps1xml ps2 psc1 psm1 reg rpm scf scr sct sh shb svg '
  + 'svgz sys url vb vbe vbs vxd wsc wsf wsh xhtml xlsm xll').split(' '));

const PICTURES = new Set(['image/jpeg', 'image/png', 'image/gif', 'image/webp', 'image/avif', 'image/bmp']);

export interface FileItem {
  key: string;
  url: string;
  name: string;
  contentType: string;
  size?: number;
  dangerous?: boolean;
}

export function extensionOf(name: string): string {
  const clean = name.replace(/[. ]+$/, '');
  const dot = clean.lastIndexOf('.');
  return dot < 0 ? '' : clean.slice(dot + 1).toLowerCase();
}

export function isDangerousName(name: string): boolean {
  return DANGEROUS.has(extensionOf(name));
}

export function formatSize(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${Math.round(bytes / 1024)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(1).replace(/\.0$/, '')} MB`;
}

/** Shown as a thumbnail and opened in the image viewer (HEIC and SVG are not: browsers cannot or must not). */
export function isPicture(contentType: string): boolean {
  return PICTURES.has(contentType.split(';')[0].trim().toLowerCase());
}

export function kindLabel(name: string, contentType: string): string {
  const e = extensionOf(name);
  if (e === 'pdf' || contentType === 'application/pdf') return 'PDF';
  if (['doc', 'docx', 'odt', 'rtf', 'pages'].includes(e)) return 'DOC';
  if (['xls', 'xlsx', 'csv', 'ods', 'numbers'].includes(e)) return 'XLS';
  if (['ppt', 'pptx', 'odp', 'key'].includes(e)) return 'PPT';
  if (['zip', 'rar', '7z', 'gz', 'tar'].includes(e)) return 'ZIP';
  if (contentType.startsWith('image/')) return 'IMG';
  if (contentType.startsWith('video/')) return 'VID';
  if (contentType.startsWith('audio/')) return 'AUD';
  if (['txt', 'md', 'ics', 'vcf', 'eml'].includes(e) || contentType.startsWith('text/')) return 'TXT';
  return 'FILE';
}

/** Adds the picked files to what is staged; whatever is not allowed stays out and is explained. */
export function addFiles<T extends { name: string; size: number }>(staged: T[], picked: T[]): { files: T[]; error: string | null } {
  const files = [...staged];
  const problems: string[] = [];
  let total = files.reduce((sum, f) => sum + f.size, 0);
  for (const f of picked) {
    if (files.some((x) => x.name === f.name && x.size === f.size)) continue;
    if (isDangerousName(f.name)) problems.push(`${f.name}: this type of file cannot be sent.`);
    else if (f.size === 0) problems.push(`${f.name} is empty.`);
    else if (f.size > MAX_FILE_BYTES) problems.push(`${f.name} is ${formatSize(f.size)}. One file can be up to ${formatSize(MAX_FILE_BYTES)}.`);
    else if (files.length >= MAX_FILES) problems.push(`${f.name} was not added: at most ${MAX_FILES} files per email.`);
    else if (total + f.size > MAX_TOTAL_BYTES) problems.push(`${f.name} was not added: files can be up to ${formatSize(MAX_TOTAL_BYTES)} together.`);
    else { files.push(f); total += f.size; }
  }
  return { files, error: problems.length ? problems.join(' ') : null };
}

/** How far each file is, when they are uploaded one after another in a single request. */
export function fileProgress(sizes: number[], sent: number): number[] {
  const all = sizes.reduce((a, b) => a + b, 0);
  let done = sent * all;
  return sizes.map((size) => {
    const part = size === 0 ? 1 : Math.max(0, Math.min(1, done / size));
    done -= size;
    return part;
  });
}

/** MMS files carry no name; build one from the type. */
export function mmsFileItems(media: { url: string; contentType: string }[], keyPrefix: string): FileItem[] {
  return media.map((m, i) => {
    const sub = (m.contentType.split('/')[1] ?? 'file').split(';')[0].replace('jpeg', 'jpg').replace(/[^a-z0-9]/gi, '');
    return { key: `${keyPrefix}-${i}`, url: m.url, name: `attachment-${i + 1}.${sub}`, contentType: m.contentType };
  });
}

export function emailFileItems(base: string, files: { id: number; name: string; contentType: string; size: number; dangerous: boolean }[] | undefined): FileItem[] {
  return (files ?? []).map((f) => ({ key: `a${f.id}`, url: `${base}/${f.id}`, name: f.name, contentType: f.contentType, size: f.size, dangerous: f.dangerous }));
}
