import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { browser } from '@wdio/globals';
import { batteryService, parseBatteryDump, probeArgument } from '../support/battery-service-dump.js';
import { apks, cleanInstallCurrent, shell, stopMonitoring } from '../support/device.js';
import { clickText, completeOnboarding, launchApplication } from '../support/ui.js';

function dump(applicationId: string, pid: string, ...args: string[]) {
    const { ANDROID_HOME, ANDROID_SERIAL } = process.env;
    assert(ANDROID_HOME && ANDROID_SERIAL);
    const result = spawnSync(
        join(ANDROID_HOME, 'platform-tools', 'adb'),
        [
            '-s',
            ANDROID_SERIAL,
            'shell',
            'dumpsys',
            'activity',
            'service',
            `${applicationId}/${batteryService}`,
            ...args,
        ],
        { encoding: 'utf8', timeout: 10_000 },
    );
    if (result.error) throw result.error;
    assert.equal(result.status, 0, 'ADB service dump failed');
    assert.equal(result.stderr, '');
    return parseBatteryDump(result.stdout, applicationId, pid);
}

type Sample = NonNullable<ReturnType<typeof parseBatteryDump>>;

async function waitForSample(probe: () => Sample | null, previous?: Sample) {
    // Retry an unchanged or unavailable sample only. Transport and protocol errors must propagate.
    for (let attempt = 0; attempt < 12; attempt++) {
        const sample = probe();
        if (sample && !previous) return sample;
        if (
            sample &&
            previous &&
            sample.fields.isInteractive === false &&
            sample.seq > previous.seq &&
            sample.elapsedMs > previous.elapsedMs
        ) {
            return sample;
        }
        await delay(1000);
    }
    throw new Error(previous ? 'No fresh screen-off sample' : 'Missing initial debug sample');
}

describe('Battery service diagnostics', () => {
    it('exposes fresh battery samples only in debug builds', async () => {
        await cleanInstallCurrent();
        await stopMonitoring();
        await launchApplication('diagnostics', 'monitor:monitor_start');
        await completeOnboarding();
        await clickText('Start monitoring');
        const { applicationId } = apks().current;
        const release = process.env.E2E_RELEASE === 'true';
        await browser.waitUntil(
            async () => {
                const services = await shell('dumpsys', ['activity', 'services', applicationId]);
                return services
                    .split(/\n\s*\* ServiceRecord/)
                    .some(
                        (block) =>
                            block.includes(`${applicationId}/.monitoring.BatteryInfoService`) &&
                            block.includes('startRequested=true') &&
                            block.includes('isForeground=true'),
                    );
            },
            { timeoutMsg: 'Battery monitoring did not enter the foreground' },
        );
        const pid = (await shell('pidof', [`${applicationId}.BIS`])).trim();
        const probe = () => dump(applicationId, pid, probeArgument);
        const first = release ? probe() : await waitForSample(probe);
        if (release) {
            assert(first === null, 'Release exposed the diagnostics interface');
        }

        for (const args of [[], ['bm-probe-v2'], [probeArgument, 'extra'], ['extra', probeArgument]]) {
            assert(
                dump(applicationId, pid, ...args) === null,
                'Unexpected payload for ordinary or incorrect arguments',
            );
        }

        await browser.pressKeyCode(3);
        try {
            await shell('input', ['keyevent', 'KEYCODE_SLEEP']);
            if (release) {
                // Give even a mistakenly included sampler time to publish in the release build.
                await delay(6000);
                assert(probe() === null, 'Release exposed a background sample');
            } else {
                assert(first);
                const background = await waitForSample(probe, first);
                // A single screen-off event should not be enough to satisfy the cadence check.
                await waitForSample(probe, background);
            }
        } finally {
            await shell('input', ['keyevent', 'KEYCODE_WAKEUP']);
            await shell('wm', ['dismiss-keyguard']);
        }
    });
});
