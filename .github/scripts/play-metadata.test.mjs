import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { readMetadata } from './play-metadata.mjs';

const tag = '1.23.4';
const code = 1_023_004;

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'play-metadata-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const base = join(root, 'fastlane/metadata/android');
  const properties = join(root, 'fdroid-version.properties');
  await writeFile(properties, `versionName=${tag}\r\nversionCode=${code}`);
  const write = async (path, text) => {
    const destination = join(base, path);
    await mkdir(dirname(destination), { recursive: true });
    await writeFile(destination, text);
  };
  await write(`en-US/changelogs/${code}.txt`, 'English notes');
  return { root, base, properties, write, read: () => readMetadata(root, tag) };
}

test('discovers languages and keeps only provided fields and current release notes', async (t) => {
  const { base, write, read } = await fixture(t);
  await write('en-US/title.txt', 'App\n');
  await write('pl/short_description.txt', 'Opis\r\n');
  await write('pl/full_description.txt', 'A\r\nB');
  await write('pl/changelogs/1.txt', 'Older notes');
  await write('es-419/video.txt', 'https://youtu.be/example');
  await write(`fil/changelogs/${code}.txt`, 'Localized notes');
  const { versionCode, locales } = await read();
  assert.equal(versionCode, code);
  const byLanguage = Object.fromEntries(locales.map((locale) => [locale.language, locale]));
  assert.equal(byLanguage['en-US'].listing.title, 'App');
  assert.equal(byLanguage['en-US'].notes, 'English notes');
  assert.deepEqual(byLanguage['pl-PL'], {
    language: 'pl-PL',
    directory: join(base, 'pl'),
    listing: { shortDescription: 'Opis', fullDescription: 'A\nB' },
  });
  assert.equal(byLanguage['es-419'].listing.video, 'https://youtu.be/example');
  assert.equal(byLanguage.fil.notes, 'Localized notes');
});

test('checks Unicode character limits for all localized text', async (t) => {
  const { write, read } = await fixture(t);
  for (const [file, limit] of [
    ['title.txt', 30],
    ['short_description.txt', 80],
    ['full_description.txt', 4000],
    [`changelogs/${code}.txt`, 500],
  ]) {
    const text = '🔋'.repeat(limit);
    await write(`de-DE/${file}`, text + 'a');
    await assert.rejects(read(), new RegExp(`exceeds ${limit}`));
    await write(`de-DE/${file}`, text);
    await read();
  }
});

test('requires current English notes and rejects empty or malformed text', async (t) => {
  const { base, write, read } = await fixture(t);
  const notes = `en-US/changelogs/${code}.txt`;
  await rm(join(base, notes));
  await write(`pl/changelogs/${code}.txt`, 'Notes');
  await assert.rejects(read(), /Missing en-US/);
  await write(notes, ' \n');
  await assert.rejects(read(), /empty/);
  await write(notes, Uint8Array.of(0xff));
  await assert.rejects(read(), /utf-8/i);
});

test('rejects duplicate locale aliases and symbolic links in the metadata tree', async (t) => {
  const { base, write, read, properties } = await fixture(t);
  await write('pl/title.txt', 'Title');
  await symlink(properties, join(base, 'pl/short_description.txt'));
  await assert.rejects(read(), /symbolic link/);
  await rm(join(base, 'pl/short_description.txt'));
  await write('pl-PL/title.txt', 'Title');
  await assert.rejects(read(), /Duplicate metadata/);
});

test('rejects prereleases, invalid version codes, mismatches and duplicate properties', async (t) => {
  const { root, properties, read } = await fixture(t);
  for (const invalid of [
    '1.23.4-beta',
    '1.23.4+1',
    '1.023.4',
    '0.0.0',
    '1.1000.0',
    '1.0.1000',
    '2100.0.1',
  ])
    await assert.rejects(readMetadata(root, invalid), /tag|packed/i);
  for (const content of [
    `versionName=1.0.0\nversionCode=${code}`,
    `versionName=${tag}\nversionCode=${code + 1}`,
    `versionName=${tag}\nversionCode=${code}\nversionCode=${code}`,
  ]) {
    await writeFile(properties, content);
    await assert.rejects(read(), /fdroid-version.properties/);
  }
});
