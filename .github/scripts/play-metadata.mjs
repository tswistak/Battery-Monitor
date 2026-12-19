import { lstat, readFile, readdir } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const utf8 = new TextDecoder('utf-8', { fatal: true });
const fields = [
  ['title.txt', 'title', 30],
  ['short_description.txt', 'shortDescription', 80],
  ['full_description.txt', 'fullDescription', 4000],
  ['video.txt', 'video'],
];

async function checkVersion(root, tag) {
  if (typeof tag !== 'string' || !/^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}$/.test(tag))
    throw new Error('Expected a stable X.Y.Z release tag');
  const [major, minor, patch] = tag.split('.').map(Number);
  const versionCode = major * 1_000_000 + minor * 1_000 + patch;
  if (minor > 999 || patch > 999 || versionCode < 1 || versionCode > 2_100_000_000)
    throw new Error(`Tag ${tag} cannot be packed into a Google Play versionCode`);

  const file = join(root, 'fdroid-version.properties');
  if (!(await lstat(file)).isFile()) throw new Error(`${file} must be a regular file`);
  const properties = utf8.decode(await readFile(file));
  for (const [key, value] of Object.entries({ versionName: tag, versionCode })) {
    const matches = [...properties.matchAll(new RegExp(`^[ \\t]*${key}[ \\t]*=(.*)$`, 'gm'))];
    if (matches.length !== 1 || matches[0][1].trim() !== String(value))
      throw new Error(`Expected exactly one ${key}=${value} in fdroid-version.properties`);
  }
  return versionCode;
}

async function optionalText(path, limit, { allowBlank = false } = {}) {
  let text;
  try {
    text = utf8
      .decode(await readFile(path))
      .replace(/\r\n?/g, '\n')
      .replace(/\n$/, '');
  } catch (error) {
    if (error.code === 'ENOENT') return undefined;
    throw error;
  }
  if (!text.trim()) {
    if (allowBlank) return undefined;
    throw new Error(`${path} is empty. Omit the file to keep the current value.`);
  }
  if (limit && [...text].length > limit) throw new Error(`${path} exceeds ${limit} characters`);
  return text;
}

export async function readMetadata(root, tag) {
  const versionCode = await checkVersion(root, tag);
  const base = resolve(root, 'fastlane/metadata/android');
  // The publishing job reads data from another revision. Never follow links out of it.
  for (const path of ['fastlane', 'fastlane/metadata', 'fastlane/metadata/android']) {
    if (!(await lstat(join(root, path))).isDirectory())
      throw new Error(`${path} must be a regular directory`);
  }
  const entries = await readdir(base, { withFileTypes: true, recursive: true });
  const link = entries.find((entry) => entry.isSymbolicLink());
  if (link) throw new Error(`Metadata cannot contain a symbolic link (${link.name})`);

  const locales = [];
  for (const entry of await readdir(base, { withFileTypes: true })) {
    if (!entry.isDirectory()) continue;
    const language = entry.name === 'pl' ? 'pl-PL' : entry.name;
    if (!/^[a-z]{2,3}(?:-(?:[A-Z]{2}|\d{3}))?$/.test(language))
      throw new Error(`Invalid Google Play locale directory ${entry.name}`);
    if (locales.some((locale) => locale.language === language))
      throw new Error(`Duplicate metadata for ${language}`);

    const directory = join(base, entry.name);
    const listing = {};
    for (const [file, field, limit] of fields) {
      const text = await optionalText(join(directory, file), limit);
      if (text !== undefined) listing[field] = text;
    }
    const notes = await optionalText(join(directory, 'changelogs', `${versionCode}.txt`), 500, {
      allowBlank: language !== 'en-US',
    });
    const locale = { language, directory, listing };
    if (notes !== undefined) locale.notes = notes;
    locales.push(locale);
  }
  if (!locales.some((locale) => locale.language === 'en-US' && locale.notes))
    throw new Error(`Missing en-US/changelogs/${versionCode}.txt`);
  return { versionCode, locales };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const { versionCode, locales } = await readMetadata(process.argv[2], process.argv[3]);
  const languages = locales.map((locale) => locale.language).join(', ');
  console.log(`Validated version ${versionCode} for ${languages}`);
}