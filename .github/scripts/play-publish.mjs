import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { readMetadata } from './play-metadata.mjs';
import { syncImages } from './play-images.mjs';

const edits = '/androidpublisher/v3/applications/codes.swistak.batterymonitor/edits';

function publisher(token, fetchImpl) {
  if (!token) throw new Error('Missing Google Play access token');
  return async (method, path, body, mediaType) => {
    const url = new URL(
      (mediaType ? '/upload' : '') + edits + path,
      'https://androidpublisher.googleapis.com',
    );
    if (mediaType) url.searchParams.set('uploadType', 'media');
    const headers = { Authorization: `Bearer ${token}` };
    if (body !== undefined) headers['Content-Type'] = mediaType ?? 'application/json';
    const response = await fetchImpl(url, {
      method,
      headers,
      body: mediaType ? body : JSON.stringify(body),
      redirect: 'error',
      signal: AbortSignal.timeout(180_000),
    });
    if (!response.ok) {
      const error = await response.json().catch(() => null);
      throw new Error(
        `Play ${method} ${path} (${response.status}): ${error?.error?.message ?? response.statusText}`,
      );
    }
    if (method !== 'DELETE') return response.json();
  };
}

async function syncListings(request, edit, locales) {
  const { listings } = await request('GET', `${edit}/listings`);
  if (!listings?.length) throw new Error('No existing Play listings found');
  const current = new Map(listings.map((item) => [item.language, item]));
  const translated = new Map();
  for (const { language, directory, listing, notes } of locales) {
    const path = `${edit}/listings/${language}`;
    const previous = current.get(language);
    if (!previous && !(listing.title && listing.shortDescription && listing.fullDescription))
      throw new Error(`New Play listing ${language} needs a title and both descriptions`);
    const changes = Object.entries(listing).filter(([field, value]) => previous?.[field] !== value);
    if (changes.length) {
      if (previous) await request('PATCH', path, Object.fromEntries(changes));
      else await request('PUT', path, { language, ...listing });
      console.log(`Updated ${language}: ${changes.map(([key]) => key).join(', ')}`);
    }
    await syncImages(request, path, directory);
    translated.set(language, notes);
  }

  // Include Console-only languages and never reuse a translation from an earlier version.
  const languages = new Set([...current.keys(), ...translated.keys()]);
  const fallback = [...languages].filter((language) => !translated.get(language));
  if (fallback.length) console.log(`Using English release notes for ${fallback.join(', ')}`);
  return [...languages].map((language) => ({
    language,
    text: translated.get(language) ?? translated.get('en-US'),
  }));
}

export async function publishPlay({ root, tag, bundlePath, mode, token, fetchImpl = fetch }) {
  if (mode !== 'validate' && mode !== 'production')
    throw new Error('GOOGLE_PLAY_MODE must be validate or production');
  const { versionCode, locales } = await readMetadata(root, tag);
  const bundle = await readFile(bundlePath);
  if (!bundle.length) throw new Error('Empty app bundle');
  const request = publisher(token, fetchImpl);
  const { id } = await request('POST', '', {});
  if (!id) throw new Error('Google Play did not return an edit ID');
  const edit = `/${encodeURIComponent(id)}`;
  let committed = false;
  try {
    const production = `${edit}/tracks/production`;
    const { releases = [] } = await request('GET', production);
    if (releases.some((release) => release.status !== 'completed'))
      throw new Error('An unfinished production rollout exists. Check Google Play Console.');
    const codes = releases.flatMap((release) => release.versionCodes.map(Number));
    if (codes.some((code) => code > versionCode))
      throw new Error('Google Play already has a newer production version');
    if (codes.includes(versionCode)) {
      console.log(`Production already includes ${versionCode}. Skipping this retry.`);
      return;
    }

    const releaseNotes = await syncListings(request, edit, locales);
    const uploaded = await request('POST', `${edit}/bundles`, bundle, 'application/octet-stream');
    if (
      uploaded.versionCode !== versionCode ||
      uploaded.sha256?.toLowerCase() !== createHash('sha256').update(bundle).digest('hex')
    )
      throw new Error('Uploaded bundle version code or SHA-256 does not match the tagged build');

    await request('PUT', production, {
      track: 'production',
      releases: [
        { name: tag, status: 'completed', versionCodes: [String(versionCode)], releaseNotes },
      ],
    });
    await request('POST', `${edit}:validate`);
    console.log(
      `Validated ${tag} (${versionCode}) with notes in ${releaseNotes.length} languages.`,
    );
    if (mode === 'production') {
      // The API default would cancel an unrelated review already in progress.
      await request('POST', `${edit}:commit?changesInReviewBehavior=ERROR_IF_IN_REVIEW`);
      committed = true;
      console.log(`Submitted ${tag} for full production rollout, subject to Play review.`);
    }
  } finally {
    if (!committed) {
      await request('DELETE', edit).catch((error) =>
        console.warn(`Could not discard uncommitted edit: ${error.message}`),
      );
    }
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  await publishPlay({
    root: process.argv[2],
    tag: process.argv[3],
    bundlePath: process.argv[4],
    mode: process.env.GOOGLE_PLAY_MODE,
    token: process.env.GOOGLE_PLAY_TOKEN,
  });
}
