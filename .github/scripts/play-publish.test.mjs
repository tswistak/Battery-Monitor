import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import test from 'node:test';
import { publishPlay } from './play-publish.mjs';

const digest = (data) => createHash('sha256').update(data).digest('hex');
const versionCode = 2_003_001;
const bundle = Buffer.from('signed bundle');
const trackPath = '/123/tracks/production';
const commitPath = '/123:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW';

async function fixture(t) {
  const root = await mkdtemp(join(tmpdir(), 'play-publish-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const bundlePath = join(root, 'app.aab');
  const write = async (relative, text) => {
    const path = join(root, 'fastlane/metadata/android', relative);
    await mkdir(dirname(path), { recursive: true });
    await writeFile(path, text);
  };
  await writeFile(bundlePath, bundle);
  await writeFile(
    join(root, 'fdroid-version.properties'),
    'versionName=2.3.1\nversionCode=2003001',
  );
  await write('en-US/changelogs/2003001.txt', 'English notes');
  await write('pl/changelogs/2003000.txt', 'Old translation');
  await write('pl/short_description.txt', 'Polski opis');
  const calls = [];
  const listings = [
    { language: 'en-US', title: 'Title' },
    {
      language: 'pl-PL',
      title: 'Polish title',
      video: 'https://youtu.be/example',
      shortDescription: 'Polski opis',
    },
    { language: 'de-DE', title: 'Console only' },
  ];
  const responses = {
    'POST ': { id: '123' },
    [`GET ${trackPath}`]: { releases: [{ status: 'completed', versionCodes: ['2003000'] }] },
    'GET /123/listings': { listings },
    'POST /123/bundles?uploadType=media': { versionCode, sha256: digest(bundle) },
    [`PUT ${trackPath}`]: {},
    'POST /123:validate': { id: '123' },
    [`POST ${commitPath}`]: { id: '123' },
    'DELETE /123': null,
  };
  const fetchImpl = async (url, { method, headers, body }) => {
    assert.equal(url.origin, 'https://androidpublisher.googleapis.com');
    assert.equal(headers.Authorization, 'Bearer synthetic');
    const upload = url.searchParams.get('uploadType') === 'media';
    const base =
      (upload ? '/upload' : '') +
      '/androidpublisher/v3/applications/codes.swistak.batterymonitor/edits';
    assert.ok(url.pathname.startsWith(base));
    const path = url.pathname.slice(base.length) + url.search;
    const key = `${method} ${path}`;
    calls.push({
      key,
      body: upload || !body ? body : JSON.parse(body),
      type: headers['Content-Type'],
    });
    assert.ok(Object.hasOwn(responses, key), `Unexpected Play request ${key}`);
    const response = responses[key];
    if (response === null) return new Response(null, { status: 204 });
    return Response.json(response, { status: response.error ? 400 : 200 });
  };
  const run = (mode = 'production') =>
    publishPlay({ root, tag: '2.3.1', bundlePath, mode, token: 'synthetic', fetchImpl });
  const release = () => calls.find((call) => call.key === `PUT ${trackPath}`).body.releases[0];
  return { write, calls, responses, run, release };
}

test('production uses the tag and exact bundle, falls back to English for all untranslated listings, then commits', async (t) => {
  const { calls, run, release } = await fixture(t);
  await run();
  const upload = calls.find(({ key }) => key.startsWith('POST /123/bundles'));
  assert.equal(upload.type, 'application/octet-stream');
  assert.deepEqual(upload.body, bundle);
  assert.deepEqual(release(), {
    name: '2.3.1',
    status: 'completed',
    versionCodes: ['2003001'],
    releaseNotes: ['en-US', 'pl-PL', 'de-DE'].map((language) => ({
      language,
      text: 'English notes',
    })),
  });
  assert.deepEqual(
    calls.slice(-2).map(({ key }) => key),
    ['POST /123:validate', `POST ${commitPath}`],
  );
});

test('a blank translation uses English even if a previous release was translated', async (t) => {
  const { write, run, release } = await fixture(t);
  await write('pl/changelogs/2003001.txt', ' \r\n');
  await run('validate');
  assert.equal(
    release().releaseNotes.find(({ language }) => language === 'pl-PL').text,
    'English notes',
  );
});

test('a partial listing can only update an existing Play language', async (t) => {
  const { write, run, calls } = await fixture(t);
  await write('fr-FR/short_description.txt', 'Court');
  await assert.rejects(run(), /New Play listing fr-FR/);
  assert.equal(calls.at(-1).key, 'DELETE /123');
  assert.ok(!calls.some(({ key }) => key.includes(':commit')));
});

test('validation preserves translations, patches only changed text and creates complete new listings without committing', async (t) => {
  const { write, calls, responses, run, release } = await fixture(t);
  await write('pl/changelogs/2003001.txt', 'Nowości');
  await write('pl/full_description.txt', 'Pełny opis');
  await write('fr-FR/title.txt', 'App');
  await write('fr-FR/short_description.txt', 'Court');
  await write('fr-FR/full_description.txt', 'Long');
  responses['PATCH /123/listings/pl-PL'] = {};
  responses['PUT /123/listings/fr-FR'] = {};
  await run('validate');
  const changes = calls.filter(({ key }) => key.includes('/listings/'));
  assert.deepEqual(changes.find(({ key }) => key.startsWith('PATCH')).body, {
    fullDescription: 'Pełny opis',
  });
  assert.deepEqual(changes.find(({ key }) => key.startsWith('PUT')).body, {
    language: 'fr-FR',
    title: 'App',
    shortDescription: 'Court',
    fullDescription: 'Long',
  });
  assert.deepEqual(
    Object.fromEntries(release().releaseNotes.map(({ language, text }) => [language, text])),
    {
      'en-US': 'English notes',
      'pl-PL': 'Nowości',
      'de-DE': 'English notes',
      'fr-FR': 'English notes',
    },
  );
  assert.deepEqual(
    calls.slice(-2).map(({ key }) => key),
    ['POST /123:validate', 'DELETE /123'],
  );
  assert.ok(!calls.some(({ key }) => key.includes(':commit')));
});

test('syncs only supplied image groups, keeps matching images and restores screenshot order', async (t) => {
  const { write, calls, responses, run } = await fixture(t);
  const base = '/123/listings/pl-PL';
  await write('pl/images/icon.png', 'icon');
  await write('pl/images/featureGraphic.jpg', 'new graphic');
  await write('pl/images/phoneScreenshots/2.png', 'second');
  await write('pl/images/phoneScreenshots/1.png', 'first');
  responses[`GET ${base}/icon`] = { images: [{ sha256: digest('icon') }] };
  responses[`GET ${base}/featureGraphic`] = { images: [{ sha256: digest('old') }] };
  responses[`POST ${base}/featureGraphic?uploadType=media`] = { image: { id: 'new' } };
  responses[`GET ${base}/phoneScreenshots`] = {
    images: [
      { id: 'b', sha256: digest('second') },
      { id: 'a', sha256: digest('first') },
    ],
  };
  responses[`DELETE ${base}/phoneScreenshots/b`] = null;
  responses[`POST ${base}/phoneScreenshots?uploadType=media`] = { image: { id: 'c' } };
  await run();
  const images = calls.filter(({ key }) => key.startsWith('POST') && key.includes('/listings/'));
  assert.deepEqual(
    images.map(({ body, type }) => [body.toString(), type]),
    [
      ['new graphic', 'image/jpeg'],
      ['second', 'image/png'],
    ],
  );
  assert.ok(calls.some(({ key }) => key === `DELETE ${base}/phoneScreenshots/b`));
});

test('invalid mode, duplicate version, downgrade or active rollout never upload a bundle', async (t) => {
  const { calls, responses, run } = await fixture(t);
  await assert.rejects(run('disabled'));
  assert.equal(calls.length, 0);
  const track = responses[`GET ${trackPath}`];
  track.releases = [{ status: 'completed', versionCodes: ['2003001'] }];
  await run();
  track.releases = [{ status: 'completed', versionCodes: ['2003002'] }];
  await assert.rejects(run(), /newer/);
  track.releases = [{ status: 'inProgress', versionCodes: ['2003000'] }];
  await assert.rejects(run(), /unfinished/);
  assert.ok(calls.every(({ key }) => ['POST ', `GET ${trackPath}`, 'DELETE /123'].includes(key)));
});

test('discards incomplete or rejected edits and never retries a blocked commit by cancelling review', async (t) => {
  for (const [endpoint, response, error] of [
    [
      'POST /123/bundles?uploadType=media',
      { versionCode: 42, sha256: digest(bundle) },
      /version code/,
    ],
    ['POST /123/bundles?uploadType=media', { versionCode, sha256: digest('wrong') }, /SHA-256/],
    ['POST /123:validate', { error: { message: 'invalid edit' } }, /invalid edit/],
    [`POST ${commitPath}`, { error: { message: 'already in review' } }, /already in review/],
  ]) {
    const { responses, calls, run } = await fixture(t);
    responses[endpoint] = response;
    await assert.rejects(run(), error);
    assert.deepEqual(
      calls.slice(-2).map(({ key }) => key),
      [endpoint, 'DELETE /123'],
    );
  }
});
