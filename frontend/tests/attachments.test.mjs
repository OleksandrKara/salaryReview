import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { loadTs } from './_load.mjs';

const a = await loadTs('../app/lib/attachments.ts');
const l = await loadTs('../app/lib/linkify.ts');
const MB = 1024 * 1024;
const f = (name, size = 10) => ({ name, size });

test('dangerous types are refused, including double extensions and trailing dots', () => {
  for (const n of ['a.exe', 'a.PDF.js', 'x.ps1.', 'run.bat', 'p.html', 'm.svg', 'k.jar']) assert.ok(a.isDangerousName(n), n);
  for (const n of ['a.pdf', 'photo.jpg', 'notes', 'sheet.xlsx']) assert.ok(!a.isDangerousName(n), n);
  const r = a.addFiles([], [f('virus.exe'), f('ok.pdf')]);
  assert.deepEqual(r.files.map((x) => x.name), ['ok.pdf']);
  assert.match(r.error, /virus\.exe: this type of file cannot be sent/);
});

test('limits per file, together and in number; the same file is not added twice', () => {
  assert.match(a.addFiles([], [f('big.pdf', 10 * MB + 1)]).error, /up to 10 MB/);
  assert.match(a.addFiles([f('a.pdf', 8 * MB)], [f('b.pdf', 8 * MB)]).error, /15 MB together/);
  assert.match(a.addFiles([], Array.from({ length: 11 }, (_, i) => f(`f${i}.txt`))).error, /at most 10/);
  assert.equal(a.addFiles([f('a.pdf')], [f('a.pdf')]).files.length, 1);
  assert.match(a.addFiles([], [f('e.txt', 0)]).error, /empty/);
  assert.equal(a.addFiles([], [f('fine.png', MB)]).error, null);
});

test('the limits are the ones the backend enforces', () => {
  const java = fs.readFileSync(new URL('../../backend/src/main/java/com/salonreview/attachment/AttachmentPolicy.java', import.meta.url), 'utf8');
  assert.ok(java.includes(`MAX_FILE_BYTES = ${a.MAX_FILE_BYTES / MB}L * 1024 * 1024`));
  assert.ok(java.includes(`MAX_TOTAL_BYTES = ${a.MAX_TOTAL_BYTES / MB}L * 1024 * 1024`));
  const set = java.slice(java.indexOf('DANGEROUS = Set.of('), java.indexOf(');', java.indexOf('DANGEROUS = Set.of(')));
  for (const [, ext] of set.matchAll(/"([a-z0-9]+)"/g)) assert.ok(a.isDangerousName(`x.${ext}`), ext);
});

test('sizes, kinds, pictures and upload progress', () => {
  assert.equal(a.formatSize(900), '900 B');
  assert.equal(a.formatSize(2048), '2 KB');
  assert.equal(a.formatSize(1.5 * MB), '1.5 MB');
  assert.equal(a.kindLabel('a.docx', ''), 'DOC');
  assert.equal(a.kindLabel('scan', 'application/pdf'), 'PDF');
  assert.ok(a.isPicture('image/jpeg'));
  assert.ok(!a.isPicture('image/svg+xml') && !a.isPicture('image/heic'));
  assert.deepEqual(a.fileProgress([10, 30], 0.5), [1, 1 / 3]);
  assert.equal(a.mmsFileItems([{ url: '/u', contentType: 'image/jpeg' }], 'm1')[0].name, 'attachment-1.jpg');
});

test('only http and mail links become links, without the punctuation after them', () => {
  const parts = l.linkify('See https://x.test/a?b=1. Or (www.y.test) or me@z.test! javascript:alert(1)');
  assert.deepEqual(parts.filter((p) => p.href).map((p) => p.href), ['https://x.test/a?b=1', 'https://www.y.test', 'mailto:me@z.test']);
  assert.equal(parts.map((p) => p.text).join(''), 'See https://x.test/a?b=1. Or (www.y.test) or me@z.test! javascript:alert(1)');
});

test('email and MMS files go through one component, and external links are safe', () => {
  for (const file of ['admin/messages/MessagesView.tsx', 'admin/leads/[id]/LeadCard.tsx', 'admin/messages/EmailBubble.tsx']) {
    assert.ok(fs.readFileSync(new URL(`../app/${file}`, import.meta.url), 'utf8').includes('AttachmentList'), file);
  }
  assert.ok(fs.readFileSync(new URL('../app/components/EmailText.tsx', import.meta.url), 'utf8').includes('rel="noopener noreferrer"'));
});
