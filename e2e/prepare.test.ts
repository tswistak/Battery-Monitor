/*
 * Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import AdmZip from 'adm-zip';
import type { ApkMetadata } from './prepare.js';
import {
    buildCurrentApks,
    isJarSignatureEntry,
    parseApkBadging,
    parseSigningCertificate,
    preComplianceApk,
    prepareApks,
    validateUpgrade,
    verifyOfflinePermissions,
    verifyPinnedFile,
    verifyReleaseDex,
} from './prepare.js';
import { parseBatteryDump } from './support/battery-service-dump.js';
import { resetBattery } from './support/device.js';
import { checkSystemAppError, launchApplication } from './support/ui.js';

test('historical APK integrity rejects changed bytes, size and unpinned input', () => {
    const directory = mkdtempSync(join(tmpdir(), 'battery-monitor-apk-integrity-'));
    try {
        const path = join(directory, 'release.apk');
        const bytes = Buffer.from('controlled APK test input');
        writeFileSync(path, bytes);
        const digest = createHash('sha256').update(bytes).digest('hex');
        verifyPinnedFile(path, { sha256: digest, size: bytes.length });
        assert.throws(() => verifyPinnedFile(path, { sha256: digest, size: bytes.length + 1 }), /size mismatch/);
        assert.throws(() => verifyPinnedFile(path, { sha256: '' }), /pinned SHA-256/);
        writeFileSync(path, 'modified input');
        assert.throws(() => verifyPinnedFile(path, { sha256: digest }), /SHA-256 mismatch/);
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('APK metadata accepts application and test APK badging without inventing a version', () => {
    assert.deepEqual(
        parseApkBadging("package: name='codes.swistak.batterymonitor' versionCode='1007003' versionName='1.7.3'"),
        { applicationId: 'codes.swistak.batterymonitor', versionCode: 1007003, versionName: '1.7.3' },
    );
    assert.deepEqual(
        parseApkBadging("package: name='codes.swistak.batterymonitor.test' versionCode='' versionName=''"),
        { applicationId: 'codes.swistak.batterymonitor.test', versionCode: 0, versionName: '' },
    );
    assert.throws(() => parseApkBadging('missing package metadata'));
});
const internet = 'android.permission.INTERNET';
const network = 'android.permission.ACCESS_NETWORK_STATE';

function manifest(...elements: string[]): string {
    return ['E: manifest (line=2)', ...elements, '  E: application (line=20)'].join('\n');
}

function permission(name: string, tag = 'uses-permission'): string {
    return `  E: ${tag} (line=4)
    A: http://schemas.android.com/apk/res/android:name(0x01010003)="${name}" (Raw: "${name}")`;
}

test('offline check allows no requests, unrelated and similarly named permissions, and permission definitions', () => {
    verifyOfflinePermissions('clean.apk', manifest());
    verifyOfflinePermissions(
        'clean.apk',
        manifest(
            permission('android.permission.WAKE_LOCK'),
            permission(`${internet}_EXTRA`),
            permission(`other.${network}`, 'uses-permission-sdk-23'),
            permission(internet, 'permission'),
            permission(network, 'meta-data'),
        ),
    );
});

test('offline check reports each exact forbidden request and the affected APK', () => {
    for (const name of [internet, network]) {
        assert.throws(() => verifyOfflinePermissions('debug.apk', manifest(permission(name))), {
            message: `Forbidden network permissions in debug.apk: ${name}`,
        });
    }
});

test('offline check lists both permissions once across SDK-specific and maxSdkVersion requests', () => {
    const limited = `${permission(internet)}\n    A: android:maxSdkVersion(0x01010271)=28`;
    const output = manifest(limited, permission(network, 'uses-permission-sdk-23'), limited);
    assert.throws(() => verifyOfflinePermissions('release.apk', output), {
        message: `Forbidden network permissions in release.apk: ${internet}, ${network}`,
    });
    const legacy = permission(internet, 'uses-permission-sdk-m').replace('E: ', 'E:\t');
    assert.throws(() => verifyOfflinePermissions('sdk.apk', manifest(legacy)), /android\.permission\.INTERNET/);
});

test('offline check fails on missing, truncated or unreadable manifest output', () => {
    const missingName = '  E: uses-permission (line=4)';
    const unresolved = `${missingName}\n    A: android:name(0x01010003)=@0x7f010001`;
    for (const output of ['', 'not a tree', 'E: manifest (line=2)', manifest(missingName), manifest(unresolved)]) {
        assert.throws(() => verifyOfflinePermissions('broken.apk', output), /Cannot inspect .*broken\.apk/);
    }
});

test('standalone APK check runs without E2E dependencies and propagates aapt2 failures', () => {
    const sdk = mkdtempSync(join(tmpdir(), 'battery-monitor-aapt2-'));
    try {
        const tools = join(sdk, 'build-tools/37.0.0');
        mkdirSync(tools, { recursive: true });
        copyFileSync(join(import.meta.dirname, 'prepare.ts'), join(sdk, 'prepare.ts'));
        const check = (exitCode: number) => {
            writeFileSync(join(tools, 'aapt2'), `#!/bin/sh\necho '${manifest()}'\nexit ${exitCode}\n`, { mode: 0o755 });
            return spawnSync(process.execPath, ['prepare.ts', '--check-permissions', 'release.apk'], {
                cwd: sdk,
                env: { ...process.env, ANDROID_SDK_ROOT: sdk },
                encoding: 'utf8',
            });
        };
        const success = check(0);
        assert.equal(success.status, 0, success.stderr);
        const failure = check(17);
        assert.equal(failure.status, 1);
        assert.match(failure.stderr, /aapt2 dump xmltree .*release\.apk --file AndroidManifest\.xml/);
    } finally {
        rmSync(sdk, { recursive: true, force: true });
    }
});

test('signing checks accept verified legacy and modern labels and reject ambiguous identities', () => {
    const digest = 'a'.repeat(64);
    assert.equal(parseSigningCertificate(`Signer #1 certificate SHA-256 digest: ${digest}`), digest);
    assert.equal(
        parseSigningCertificate(
            `V3.0 Signer: certificate SHA-256 digest: ${digest}\nV2 Signer: certificate SHA-256 digest: ${digest}`,
        ),
        digest,
    );
    assert.throws(() => parseSigningCertificate('no certificate'));
    assert.throws(() =>
        parseSigningCertificate(
            `Signer #1 certificate SHA-256 digest: ${digest}\nSigner #2 certificate SHA-256 digest: ${'b'.repeat(64)}`,
        ),
    );
});

test('payload preservation excludes only JAR signature envelopes, retaining META-INF services and metadata', () => {
    for (const name of [
        'META-INF/MANIFEST.MF',
        'META-INF/CERT.SF',
        'META-INF/CERT.RSA',
        'META-INF/CERT.DSA',
        'META-INF/CERT.EC',
        'meta-inf/cert.sf',
    ]) {
        assert.equal(isJarSignatureEntry(name), true, name);
    }
    for (const name of [
        'META-INF/',
        'META-INF/services/example.Service',
        'META-INF/com/android/build/gradle/app-metadata.properties',
        'META-INF/example.kotlin_module',
        'META-INF/nested/CERT.RSA',
        'classes.dex',
        'AndroidManifest.xml',
    ]) {
        assert.equal(isJarSignatureEntry(name), false, name);
    }
});

function apk(versionCode: number): ApkMetadata {
    return {
        path: '/controlled/application.apk',
        applicationId: 'codes.swistak.batterymonitor',
        versionCode,
        versionName: '1.7.3',
        signerSha256: 'a'.repeat(64),
        sha256: 'b'.repeat(64),
        size: 100,
        legacyWidgetProviders: ['BatteryInfoAppWidgetProvider', 'FullAppWidgetProvider'],
        sharedUserId: 'historical shared UID',
        sharedUserMaxSdkVersion: 'historical maximum SDK',
    };
}

test('upgrade preflight rejects incompatible package, signing, versions and historical manifest changes', () => {
    const older = apk(1007003);
    const current = apk(1007004);
    validateUpgrade(older, current, older.applicationId);
    for (const change of [
        { applicationId: `${older.applicationId}.debug` },
        { signerSha256: 'c'.repeat(64) },
        { versionCode: 1007003 },
        { versionCode: 1007002 },
        { versionCode: 0 },
        { legacyWidgetProviders: ['FullAppWidgetProvider'] },
        { sharedUserId: null },
        { sharedUserMaxSdkVersion: null },
    ]) {
        assert.throws(
            () => validateUpgrade(older, { ...current, ...change }, older.applicationId),
            `Unexpected accepted upgrade metadata: ${JSON.stringify(change)}`,
        );
    }
});

test('pre-compliance baseline requires a forward upgrade even when the version name is unchanged', () => {
    const older = { ...apk(2002001), ...preComplianceApk };
    assert.equal(older.versionName, '2.2.1');
    assert.equal(older.versionCode, 2002001);
    assert.throws(() => validateUpgrade(older, older, older.applicationId), /must exceed baseline/);
    validateUpgrade(older, { ...older, versionCode: 2002002 }, older.applicationId);
});

const app = 'codes.swistak.batterymonitor';
const header = `SERVICE ${app}/.monitoring.BatteryInfoService 5c1f3a pid=76 user=0\n  Client:\n`;
const ordinary = `${header}    nothing to dump\n`;
const parse = (dump: string) => parseBatteryDump(dump, app, '76');
const sample = (fields: string) =>
    `${header}    BM_PROBE_V1 {"v":1,"seq":0,"elapsedMs":75,"ageMs":2,"fields":{${fields}}}\n`;

test('only a complete ordinary client response proves that the probe is absent', () => {
    assert.equal(parse(ordinary), null);
    for (const invalid of [
        '',
        'No services match\n',
        header,
        ordinary.trimEnd(),
        ordinary.replace('pid=76', 'pid=(not running)'),
        ordinary.replace('pid=76', 'pid=75'),
        ordinary.replace('BatteryInfoService', 'OtherService'),
        ordinary.replace('nothing to dump', 'Timeout'),
        `${ordinary}Error: timeout\n`,
        ordinary + sample('"isCharging":true'),
    ]) {
        assert.throws(() => parse(invalid));
    }
});

test('preserves exact signed integers and validates the debug envelope and telemetry', () => {
    const result = parse(sample('"currentNowUa":-32,"energyCounterNwh":9223372036854775807,"isCharging":false'));
    assert.equal(result?.fields.energyCounterNwh, 9223372036854775807n);
    assert.equal(result.fields.isCharging, false);
    const valid = sample('"currentSource":"root","thermalHeadroom":0.5');
    assert(parse(valid));
    for (const invalid of [
        valid + valid,
        valid.replace('V1 ', 'V1  '),
        valid.replace('"v":1', '"v":1.0'),
        valid.replace('"v":1', '"v":1,"v":1'),
        valid.replace('"ageMs":2', '"ageMs":15001'),
        valid.replace('"seq":0', '"seq":-1'),
        sample(''),
        sample('"oemSource":"private"'),
        sample('"serial":123'),
        sample('"thermalHeadroom":1e999'),
        sample('"currentScale":null'),
        sample('"currentScale":[]'),
        sample('"currentNowUa":9223372036854775808'),
        sample('"broadcastAgeMs":-1'),
        sample('"isCharging":0'),
        sample('"levelPct":1,"levelPct":2'),
    ]) {
        assert.throws(() => parse(invalid));
    }
});

test('release preflight checks all APK and AAB DEX files and rejects leaked debug probes even after R8', () => {
    const root = mkdtempSync(join(tmpdir(), 'battery-monitor-dex-'));
    try {
        const bundle = join(root, 'app/build/outputs/bundle/release');
        mkdirSync(bundle, { recursive: true });
        mkdirSync(join(root, 'e2e/build/reports'), { recursive: true });
        const path = join(root, 'app-release.apk');
        const code = ['first', 'second'];
        const apk = new AdmZip();
        apk.addFile('classes.dex', Buffer.from(code[0]));
        const manifest = Buffer.from('manifest');
        apk.addFile('AndroidManifest.xml', manifest);
        apk.addFile('classes2.dex', Buffer.from(code[1]));
        apk.writeZip(path);
        const options = {
            isObfuscationEnabled: true,
            isShrinkingEnabled: true,
            isOptimizationsEnabled: true,
            isDebugModeEnabled: false,
        };
        const serviceMapping = 'codes.swistak.batterymonitor.monitoring.BatteryInfoService -> a:\n';
        const writeBundle = (flags: typeof options, secondary = code[1], mapping = serviceMapping, xml = manifest) => {
            const archive = new AdmZip();
            archive.addFile('base/manifest/AndroidManifest.xml', xml);
            const dexFiles = code.map((bytes) => ({ checksum: createHash('sha256').update(bytes).digest('hex') }));
            archive.addFile('base/dex/classes.dex', Buffer.from(code[0]));
            archive.addFile('base/dex/classes2.dex', Buffer.from(secondary));
            archive.addFile('BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map', Buffer.from(mapping));
            archive.addFile(
                'BUNDLE-METADATA/com.android.tools/r8.json',
                Buffer.from(JSON.stringify({ options: flags, dexFiles })),
            );
            archive.writeZip(join(bundle, 'app-release.aab'));
        };
        for (const key of ['isObfuscationEnabled', 'isShrinkingEnabled', 'isOptimizationsEnabled']) {
            writeBundle({ ...options, [key]: false });
            assert.throws(() => verifyReleaseDex(root, path), /disabled/);
        }
        writeBundle({ ...options, isDebugModeEnabled: true });
        assert.throws(() => verifyReleaseDex(root, path), /release mode/);
        writeBundle(options);
        verifyReleaseDex(root, path);
        for (const token of [
            'BM_PROBE_V1',
            'bm-probe-v1',
            'Lcodes/swistak/batterymonitor/monitoring/probe/DebugProbe;',
            'BM_CTRL_V1',
            '.wizard-access',
            '.wizard-monitor',
            'WizardAccessProvider',
            'WizardMonitorProvider',
        ]) {
            const injected = `second\u0000${token}\u0000`;
            writeBundle(options, injected);
            assert.throws(
                () => verifyReleaseDex(root, path),
                /Debug probe token .* in release AAB: base\/dex\/classes2\.dex/,
            );
            writeBundle(options);
            apk.updateFile('classes2.dex', Buffer.from(injected));
            apk.writeZip(path);
            assert.throws(() => verifyReleaseDex(root, path), /Debug probe token .* in release APK: classes2\.dex/);
            apk.updateFile('classes2.dex', Buffer.from(code[1]));
            apk.writeZip(path);
        }
        writeBundle(options, code[1], '');
        assert.throws(() => verifyReleaseDex(root, path), /Missing release service mapping/);
        writeBundle(
            options,
            code[1],
            `${serviceMapping}    1:4:void codes.swistak.batterymonitor.monitoring.probe.DebugProbe.run():1:4 -> b`,
        );
        assert.throws(() => verifyReleaseDex(root, path), /Debug probe implementation in release R8 mapping/);
        for (const provider of ['WizardAccessProvider', 'WizardMonitorProvider']) {
            const name = `codes.swistak.batterymonitor.testsupport.${provider}`;
            writeBundle(options, code[1], `${serviceMapping}${name} -> b:`);
            assert.throws(() => verifyReleaseDex(root, path), /Debug provider .* in release R8 mapping/);
        }
        for (const suffix of ['.wizard-access', '.wizard-monitor']) {
            const authority = `codes.swistak.batterymonitor${suffix}`;
            writeBundle(options, code[1], serviceMapping, Buffer.from(authority));
            assert.throws(() => verifyReleaseDex(root, path), /Debug provider token .* in release AAB/);
            writeBundle(options);
            apk.updateFile('AndroidManifest.xml', Buffer.from(authority, 'utf16le'));
            apk.writeZip(path);
            assert.throws(() => verifyReleaseDex(root, path), /Debug provider token .* in release APK/);
            apk.updateFile('AndroidManifest.xml', manifest);
            apk.writeZip(path);
        }
        writeBundle(options, 'changed');
        assert.throws(() => verifyReleaseDex(root, path), /AAB code differs/);
        writeBundle(options);
        apk.updateFile('classes2.dex', Buffer.from('changed'));
        apk.writeZip(path);
        assert.throws(() => verifyReleaseDex(root, path), /APK code differs/);
    } finally {
        rmSync(root, { recursive: true, force: true });
    }
});

test('fresh build invokes repository Gradle with bounded resources and propagates a real subprocess failure', () => {
    const directory = mkdtempSync(join(tmpdir(), 'battery-monitor-apk-build-'));
    try {
        writeFileSync(
            join(directory, 'gradlew'),
            `#!${process.execPath}
require('node:fs').writeFileSync('build-arguments.json', JSON.stringify(process.argv.slice(2)));
console.error('controlled build failure');
process.exit(17);
`,
            { mode: 0o755 },
        );
        assert.throws(() => buildCurrentApks(directory));
        assert.deepEqual(JSON.parse(readFileSync(join(directory, 'build-arguments.json'), 'utf8')), [
            '--max-workers=2',
            '-Dorg.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=1g',
            '-Pe2e',
            ':app:assembleDebug',
            ':e2eHelper:assembleDebug',
        ]);
        assert.throws(() => buildCurrentApks(directory, true));
        assert.deepEqual(JSON.parse(readFileSync(join(directory, 'build-arguments.json'), 'utf8')).slice(2), [
            '-Pe2e',
            '-Pe2eRelease',
            ':app:assembleRelease',
            ':app:bundleRelease',
            ':e2eHelper:assembleDebug',
        ]);
        assert.match(
            readFileSync(join(directory, 'e2e/build/reports/preparation-build.txt'), 'utf8'),
            /controlled build failure/,
        );
    } finally {
        rmSync(directory, { recursive: true, force: true });
    }
});

test('failed preparation removes stale APK metadata before checking prerequisites', async () => {
    const directory = mkdtempSync(join(tmpdir(), 'battery-monitor-apk-preflight-'));
    const previousSdk = process.env.ANDROID_SDK_ROOT;
    const previousHome = process.env.ANDROID_HOME;
    try {
        mkdirSync(join(directory, 'e2e/build'), { recursive: true });
        writeFileSync(join(directory, 'e2e/build/apks.json'), '{"current":"stale"}');
        process.env.ANDROID_SDK_ROOT = join(directory, 'missing-sdk');
        process.env.ANDROID_HOME = join(directory, 'missing-sdk');
        await assert.rejects(prepareApks(directory), /installed Android SDK/);
        assert.equal(existsSync(join(directory, 'e2e/build/apks.json')), false);
    } finally {
        if (previousSdk === undefined) delete process.env.ANDROID_SDK_ROOT;
        else process.env.ANDROID_SDK_ROOT = previousSdk;
        if (previousHome === undefined) delete process.env.ANDROID_HOME;
        else process.env.ANDROID_HOME = previousHome;
        rmSync(directory, { recursive: true, force: true });
    }
});

test('battery cleanup waits for the selected ADB transport once and propagates a native failure', async () => {
    const directory = mkdtempSync(join(tmpdir(), 'battery-monitor-battery-cleanup-'));
    const previousHome = process.env.ANDROID_HOME;
    const previousSerial = process.env.ANDROID_SERIAL;
    const platformTools = join(directory, 'platform-tools');
    const invocations = join(platformTools, 'invocations.jsonl');
    const expectedArguments = ['-s', 'controlled-emulator', 'wait-for-device', 'shell', 'dumpsys', 'battery', 'reset'];
    try {
        mkdirSync(platformTools);
        writeFileSync(
            join(platformTools, 'adb'),
            `#!${process.execPath}
const fs = require('node:fs');
const path = require('node:path');
fs.appendFileSync(path.join(__dirname, 'invocations.jsonl'), JSON.stringify(process.argv.slice(2)) + '\\n');
if (fs.existsSync(path.join(__dirname, 'fail'))) process.exit(17);
`,
            { mode: 0o755 },
        );
        process.env.ANDROID_HOME = directory;
        process.env.ANDROID_SERIAL = 'controlled-emulator';

        await resetBattery();
        assert.deepEqual(
            readFileSync(invocations, 'utf8')
                .trim()
                .split('\n')
                .map((line) => JSON.parse(line)),
            [expectedArguments],
        );

        writeFileSync(join(platformTools, 'fail'), 'controlled native failure');
        await assert.rejects(() => resetBattery(), { status: 17 });
        assert.deepEqual(
            readFileSync(invocations, 'utf8')
                .trim()
                .split('\n')
                .map((line) => JSON.parse(line)),
            [expectedArguments, expectedArguments],
        );
    } finally {
        if (previousHome === undefined) delete process.env.ANDROID_HOME;
        else process.env.ANDROID_HOME = previousHome;
        if (previousSerial === undefined) delete process.env.ANDROID_SERIAL;
        else process.env.ANDROID_SERIAL = previousSerial;
        rmSync(directory, { recursive: true, force: true });
    }
});

test('system UI preparation closes only known launcher ANRs and preserves other app failures', async (context) => {
    const previousBrowser = globalThis._wdioGlobals.get('browser');
    const hadBrowser = globalThis._wdioGlobals.has('browser');
    const warnings = context.mock.method(console, 'warn', () => {});
    let visible = false;
    let title = '';
    let clicks = 0;
    let waits = 0;
    const selectors: string[] = [];
    // WDIO's locked globals package resolves its browser proxy through this registration.
    globalThis._wdioGlobals.set('browser', {
        async $(selector: string) {
            selectors.push(selector);
            if (selector.endsWith('.resourceId("android:id/alertTitle")')) {
                assert.equal(
                    selector,
                    'android=new UiSelector().packageName("android").resourceId("android:id/alertTitle")',
                );
                return {
                    async getText() {
                        return title;
                    },
                };
            }
            assert.equal(
                selector,
                'android=new UiSelector().packageName("android").resourceId("android:id/aerr_close")',
            );
            return {
                async isDisplayed() {
                    return visible;
                },
                async click() {
                    clicks++;
                    visible = false;
                },
                async waitForDisplayed(options: { reverse: boolean; timeout: number; timeoutMsg: string }) {
                    waits++;
                    assert.equal(options.reverse, true);
                    assert.equal(options.timeout, 20_000);
                    assert.equal(options.timeoutMsg, `Launcher ANR dialog did not close: ${title}`);
                    assert.equal(visible, false);
                },
            };
        },
    });
    try {
        for (const scenario of [
            { title: null, preparation: true, dismiss: false },
            { title: "Pixel Launcher isn't responding", preparation: true, dismiss: true },
            { title: "Quickstep isn't responding", preparation: true, dismiss: true },
            { title: "Pixel Launcher isn't responding", preparation: false, dismiss: false },
            { title: "Quickstep isn't responding", preparation: false, dismiss: false },
            { title: "Battery Monitor isn't responding", preparation: true, dismiss: false },
            { title: 'Battery Monitor keeps stopping', preparation: true, dismiss: false },
            { title: "System UI isn't responding", preparation: true, dismiss: false },
            { title: "Unknown application isn't responding", preparation: true, dismiss: false },
            { title: 'Quickstep keeps stopping', preparation: true, dismiss: false },
        ]) {
            title = scenario.title ?? '';
            visible = scenario.title !== null;
            const previousClicks = clicks;
            const previousWaits = waits;
            const previousWarnings = warnings.mock.calls.length;
            selectors.length = 0;
            const check = scenario.preparation
                ? checkSystemAppError({ dismissBootLauncherAnr: true })
                : checkSystemAppError();
            if (scenario.title !== null && !scenario.dismiss) {
                await assert.rejects(check, { message: `Android app error blocks E2E: ${title}` });
                assert.equal(visible, true, `Must preserve ${title}`);
            } else {
                await check;
            }
            assert.equal(selectors.length, scenario.title === null ? 1 : 2);
            assert.equal(clicks - previousClicks, scenario.dismiss ? 1 : 0, title);
            assert.equal(waits - previousWaits, scenario.dismiss ? 1 : 0, title);
            assert.equal(warnings.mock.calls.length - previousWarnings, scenario.dismiss ? 1 : 0, title);
            if (scenario.dismiss) {
                assert.equal(visible, false);
                assert.equal(
                    warnings.mock.calls[previousWarnings].arguments[0],
                    `Closing unrelated emulator dialog: ${title}`,
                );
            }
        }
    } finally {
        if (hadBrowser) globalThis._wdioGlobals.set('browser', previousBrowser);
        else globalThis._wdioGlobals.delete('browser');
        warnings.mock.restore();
    }
});

test('startup handles notification permission before waiting for the application foreground', async () => {
    const hadBrowser = globalThis._wdioGlobals.has('browser');
    const previousBrowser = globalThis._wdioGlobals.get('browser');
    let permissionVisible = true;
    let clicks = 0;
    globalThis._wdioGlobals.set('browser', {
        async execute(command: string, options: { component: string }) {
            assert.equal(command, 'mobile: startActivity');
            assert.equal(options.component, 'codes.swistak.batterymonitor/.app.BatteryInfoActivity');
        },
        async $(selector: string) {
            if (selector.includes('android:id/aerr_close'))
                return {
                    async isDisplayed() {
                        return false;
                    },
                };
            assert.equal(
                selector,
                'android=new UiSelector().resourceId("com.android.permissioncontroller:id/permission_allow_button")',
            );
            return {
                async isDisplayed() {
                    return permissionVisible;
                },
                async click() {
                    clicks++;
                    permissionVisible = false;
                },
            };
        },
        async getCurrentPackage() {
            return permissionVisible ? 'com.google.android.permissioncontroller' : 'codes.swistak.batterymonitor';
        },
        async waitUntil(condition: () => Promise<boolean>) {
            assert.equal(await condition(), false, 'Permission must be handled before the normal foreground poll');
            assert.equal(await condition(), true, 'Startup must continue after permission acknowledgement');
        },
    });
    try {
        await launchApplication();
        assert.equal(clicks, 1);
        assert.equal(permissionVisible, false);
    } finally {
        if (hadBrowser) globalThis._wdioGlobals.set('browser', previousBrowser);
        else globalThis._wdioGlobals.delete('browser');
    }
});
