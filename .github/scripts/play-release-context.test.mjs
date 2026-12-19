import assert from 'node:assert/strict';
import test from 'node:test';
import { API_URL, REPOSITORY, REPOSITORY_URL } from '../../website/scripts/content/github.mjs';
import { resolvePlayRelease } from './play-release-context.mjs';

const tag = '2.9.0';
const sha = 'a'.repeat(40);
const otherSha = 'b'.repeat(40);
const owner = { full_name: REPOSITORY };
const fork = { full_name: 'someone/fork' };

function fixture() {
  const workflow = { id: 8, path: '.github/workflows/release-apk.yml' };
  const run = {
    id: 12,
    run_attempt: 2,
    workflow_id: workflow.id,
    path: workflow.path,
    name: 'Build APK Release',
    event: 'push',
    status: 'completed',
    conclusion: 'success',
    repository: owner,
    head_repository: owner,
    head_sha: sha,
    head_branch: tag,
  };
  const event = { action: 'completed', workflow_run: { ...run }, repository: owner };
  const context = { eventName: 'workflow_run', repository: REPOSITORY, event };
  const release = {
    id: 47,
    tag_name: tag,
    published_at: '2026-03-16T00:00:00Z',
    draft: false,
    prerelease: false,
  };
  const releases = [release];
  const assets = ['apk', 'apk.asc'].map((suffix, index) => {
    const name = `battery-monitor-${tag}.${suffix}`;
    return {
      id: index + 34,
      name,
      size: 100,
      state: 'uploaded',
      updated_at: release.published_at,
      browser_download_url: `${REPOSITORY_URL}/releases/download/${tag}/${name}`,
    };
  });
  const ref = { object: { type: 'commit', sha } };
  const responses = {
    '/actions/runs/12': run,
    '/actions/workflows/release-apk.yml': workflow,
    '/releases?per_page=100&page=1': releases,
    '/releases/47/assets?per_page=100&page=1': assets,
    [`/git/ref/tags/${tag}`]: ref,
  };
  const resolve = () =>
    resolvePlayRelease(context, {
      fetchImpl: async (url) => {
        const data = responses[url.slice(API_URL.length)];
        return data ? Response.json(data) : new Response(null, { status: 404 });
      },
    });
  return { resolve, context, event, workflow, run, release, releases, assets, ref, responses };
}

test('authorizes the release tag and commit, including an annotated tag and a rerun', async () => {
  const { resolve, ref, responses } = fixture();
  for (const annotated of [false, true]) {
    if (annotated) {
      ref.object = { type: 'tag', sha: otherSha };
      responses[`/git/tags/${otherSha}`] = { object: { type: 'commit', sha } };
    }
    const result = await resolve();
    assert.equal(result.publish, true);
    assert.equal(result.tag, tag);
    assert.equal(result.sha, sha);
  }
});

test('ignores branches, prereleases and build metadata even with the same base version', async () => {
  for (const name of ['master', 'v2.9.0', '2.9.0-rc.1', '2.9.0+build.2', '02.9.0', null]) {
    const { resolve, event } = fixture();
    event.workflow_run.head_branch = name;
    assert.equal((await resolve()).publish, false);
  }
});

test('rejects manual triggers, forks and untrusted or stale upstream runs', async () => {
  for (const change of [
    ({ context }) => (context.eventName = 'workflow_dispatch'),
    ({ context }) => (context.repository = fork.full_name),
    ({ event }) => (event.action = 'requested'),
    ({ event }) => (event.repository = fork),
    ({ event }) => (event.workflow_run.id = 0),
    ({ event }) => (event.workflow_run.head_sha = 'invalid'),
    ({ event }) => (event.workflow_run.conclusion = 'failure'),
    ({ event }) => (event.workflow_run.head_repository = fork),
    ({ workflow }) => (workflow.id = 99),
    ({ workflow }) => (workflow.path = '.github/workflows/other.yml'),
    ({ run }) => (run.id = 99),
    ({ run }) => (run.run_attempt = 3),
    ({ run }) => (run.workflow_id = 99),
    ({ run }) => (run.event = 'pull_request'),
    ({ run }) => (run.conclusion = 'cancelled'),
    ({ run }) => (run.status = 'in_progress'),
    ({ run }) => (run.head_repository = fork),
    ({ run }) => (run.head_sha = otherSha),
    ({ run }) => (run.head_branch = 'master'),
  ]) {
    const data = fixture();
    change(data);
    await assert.rejects(data.resolve(), /APK release/);
  }
});

test('requires a published stable release, matching tag, uploaded APK and .asc signature', async () => {
  for (const change of [
    ({ release }) => (release.draft = true),
    ({ release }) => (release.prerelease = true),
    ({ release }) => (release.published_at = null),
    ({ release }) => (release.tag_name = '2.8.0'),
    ({ ref }) => (ref.object.sha = otherSha),
    ({ assets }) => (assets[0].state = 'starter'),
    ({ assets }) => (assets[1].size = 0),
    ({ assets }) => assets.pop(),
    ({ assets }) => {
      for (const asset of assets) {
        asset.name = asset.name.replace('battery-monitor-', 'other-');
        asset.browser_download_url = asset.browser_download_url.replace(
          'battery-monitor-',
          'other-',
        );
      }
    },
    ({ responses }) => delete responses['/actions/runs/12'],
  ]) {
    const data = fixture();
    change(data);
    await assert.rejects(data.resolve());
  }
});

test('does not republish older versions, even if an old release was recreated more recently', async () => {
  const { resolve, releases, release } = fixture();
  releases.push(
    { ...release, tag_name: '3.0.0-rc.1' },
    { ...release, tag_name: '3.0.0', draft: true },
  );
  assert.equal((await resolve()).publish, true);
  releases.push({ ...release, tag_name: '2.10.0', published_at: '2026-03-15T00:00:00Z' });
  assert.equal((await resolve()).publish, false);
});
