import { appendFileSync, readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import {
  API_URL,
  REPOSITORY,
  listReleaseAssets,
  listReleases,
  request,
  resolveTagCommit,
  selectReleaseAssets,
  stableReleases,
} from '../../website/scripts/content/github.mjs';

const releasePath = '.github/workflows/release-apk.yml';
const stableTag = /^(?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2}$/;
const skip = (reason) => ({ publish: false, reason });

function isReleaseRun(run) {
  return (
    run?.name === 'Build APK Release' &&
    run.path === releasePath &&
    run.event === 'push' &&
    run.status === 'completed' &&
    run.conclusion === 'success' &&
    run.repository?.full_name === REPOSITORY &&
    run.head_repository?.full_name === REPOSITORY
  );
}

export async function resolvePlayRelease({ eventName, event, repository }, options = {}) {
  const trigger = event.workflow_run;
  if (
    eventName !== 'workflow_run' ||
    event.action !== 'completed' ||
    repository !== REPOSITORY ||
    event.repository?.full_name !== REPOSITORY ||
    !isReleaseRun(trigger)
  )
    throw new Error('Expected a successful APK release from the owning repository');

  const { id, head_branch: tag, head_sha: sha } = trigger;
  if (typeof tag !== 'string' || !stableTag.test(tag))
    return skip('Only plain X.Y.Z tags qualify for Google Play');
  if (!Number.isSafeInteger(id) || id < 1 || typeof sha !== 'string' || !/^[a-f0-9]{40}$/.test(sha))
    throw new Error('Invalid APK release run ID or commit');

  // A workflow name alone is not unique. Recheck the run and its attempt on every retry.
  const [run, workflow] = await Promise.all([
    request(`${API_URL}/actions/runs/${id}`, options),
    request(`${API_URL}/actions/workflows/release-apk.yml`, options),
  ]);
  if (
    !isReleaseRun(run) ||
    run.id !== id ||
    !Number.isSafeInteger(run.run_attempt) ||
    run.run_attempt < 1 ||
    run.run_attempt !== trigger.run_attempt ||
    !Number.isSafeInteger(workflow.id) ||
    workflow.id < 1 ||
    workflow.path !== releasePath ||
    run.workflow_id !== workflow.id ||
    trigger.workflow_id !== workflow.id ||
    run.head_branch !== tag ||
    run.head_sha !== sha
  )
    throw new Error('Upstream run no longer matches the successful APK release');

  const releases = stableReleases(await listReleases(options));
  const release = releases.find((item) => item.tag_name === tag);
  if (!release) throw new Error(`No published stable GitHub release for ${tag}`);
  const newer = releases.find(
    ({ tag_name: other }) =>
      stableTag.test(other) && other.localeCompare(tag, 'en', { numeric: true }) > 0,
  );
  if (newer) return skip(`GitHub already has a newer stable release (${newer.tag_name})`);

  if ((await resolveTagCommit(tag, options)) !== sha)
    throw new Error(`Tag ${tag} does not match the successful APK release commit`);
  const { releaseAssets } = selectReleaseAssets(await listReleaseAssets(release, options), tag);
  const apk = `battery-monitor-${tag}.apk`;
  if (releaseAssets.apk.name !== apk || releaseAssets.signature?.name !== `${apk}.asc`)
    throw new Error(`Expected the published ${apk} and its .asc signature`);
  return { publish: true, tag, sha, reason: `Verified GitHub release ${tag} at ${sha}` };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const result = await resolvePlayRelease(
    {
      eventName: process.env.GITHUB_EVENT_NAME,
      event: JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8')),
      repository: process.env.GITHUB_REPOSITORY,
    },
    { token: process.env.GITHUB_TOKEN },
  );
  const outputs = result.publish
    ? `publish=true\ntag=${result.tag}\nsha=${result.sha}\n`
    : 'publish=false\n';
  appendFileSync(process.env.GITHUB_OUTPUT, outputs);
  console.log(result.reason);
}
