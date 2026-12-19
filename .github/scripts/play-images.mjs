import { createHash } from 'node:crypto';
import { readdir, readFile } from 'node:fs/promises';
import { join } from 'node:path';

const graphics = ['icon', 'featureGraphic', 'tvBanner'];
const screenshots = [
  'phoneScreenshots',
  'sevenInchScreenshots',
  'tenInchScreenshots',
  'tvScreenshots',
  'wearScreenshots',
];

async function imageFiles(directory) {
  try {
    return (await readdir(directory, { withFileTypes: true }))
      .filter((entry) => entry.isFile() && /\.(png|jpe?g)$/i.test(entry.name))
      .map((entry) => entry.name)
      .sort();
  } catch (error) {
    if (error.code === 'ENOENT') return [];
    throw error;
  }
}

async function syncGroup(request, path, files, ordered) {
  const { images = [] } = await request('GET', path);
  const local = [];
  for (const file of files) {
    const bytes = await readFile(file);
    if (!bytes.length) throw new Error(`Empty Play image: ${file}`);
    local.push({
      bytes,
      type: /\.png$/i.test(file) ? 'image/png' : 'image/jpeg',
      hash: createHash('sha256').update(bytes).digest('hex'),
    });
  }

  // Screenshots can only be appended. Keep the longest prefix already in order,
  // remove surplus screenshots and append the remaining files sequentially.
  let next = 0;
  let removed = 0;
  for (const image of images) {
    if (next < local.length && image.sha256?.toLowerCase() === local[next].hash) {
      next++;
    } else if (ordered) {
      if (!image.id) throw new Error(`Missing Play image ID for ${path}`);
      await request('DELETE', `${path}/${encodeURIComponent(image.id)}`);
      removed++;
    }
  }
  for (const { bytes, type } of local.slice(next)) {
    const result = await request('POST', path, bytes, type);
    if (!result.image) throw new Error(`Google Play did not accept the image for ${path}`);
  }
  if (removed || next < local.length)
    console.log(`${path}: kept ${next}, removed ${removed}, uploaded ${local.length - next}`);
}

export async function syncImages(request, listingPath, directory) {
  const root = join(directory, 'images');
  const files = await imageFiles(root);
  for (const type of graphics) {
    const matches = files.filter((file) => file.slice(0, file.lastIndexOf('.')) === type);
    if (matches.length > 1) throw new Error(`More than one ${type} in ${root}`);
    if (matches.length)
      await syncGroup(request, `${listingPath}/${type}`, [join(root, matches[0])], false);
  }
  for (const type of screenshots) {
    const folder = join(root, type);
    const paths = (await imageFiles(folder)).map((file) => join(folder, file));
    if (paths.length > 8) throw new Error(`More than eight screenshots in ${folder}`);
    if (paths.length) await syncGroup(request, `${listingPath}/${type}`, paths, true);
  }
}
