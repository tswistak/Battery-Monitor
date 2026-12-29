/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/

import assert from 'node:assert/strict';
import { browser, expect } from '@wdio/globals';
import { expectedComponentHistory, parseExactJson } from '../support/component-history.js';
import {
    appId,
    cleanInstallCurrent,
    cleanScenario,
    directory,
    helperProbe,
    pullSharedFile,
    pushSharedFile,
    readLivePreferences,
    readLogRows,
    seedBackupData,
    shell,
} from '../support/device.js';
import {
    chooseAutomaticExportFolder,
    chooseImportFile,
    clickText,
    completeOnboarding,
    launchApplication,
    requireText,
    saveBackupThroughFilePicker,
} from '../support/ui.js';

const settingsFile = 'codes.swistak.batterymonitor_preferences';
const oldRecord = {
    status: 3,
    charge: 62,
    time: 1_600_000_000_000,
    temperature: null,
    voltage: null,
    currentMicroAmps: null,
    remainingChargeMicroampHours: null,
};
const componentHistoryTime = 1_700_000_000_000;
const currentRecords = expectedComponentHistory(componentHistoryTime);
const csvHeader =
    'date,time,status,charge_percentage,degrees_celsius,degrees_fahrenheit,volts,Current (µA),Remaining charge (µAh),Power (W)';
const csvHistoryColumns = [
    'power_monitors_v1',
    'remaining_charge_reliability_v1',
    'current_source_v1',
    'current_multiplier_v1',
    'corrected_current_ua_v1',
];
const oldCsvRow = '9/13/20,2:26:40 PM,Discharging,62,,,,,,';

async function openExport(format: string) {
    await browser.$('~More actions').click();
    await clickText('Export logs');
    await requireText('Export format');
    await clickText(format);
}

type ExportWatermark = { time: number; id: number };

async function exported(expectedWatermark: ExportWatermark) {
    // The action becomes enabled when the export finishes; file assertions below verify its result.
    await browser.$('~More actions').waitForEnabled({ timeout: 20_000 });
    await browser.waitUntil(
        async () => {
            const actual = await watermark();
            return actual.time === expectedWatermark.time && actual.id === expectedWatermark.id;
        },
        { timeout: 20_000, timeoutMsg: `Expected manual export watermark ${JSON.stringify(expectedWatermark)}` },
    );
}

async function watermark(automatic = false): Promise<ExportWatermark> {
    const prefs = await readLivePreferences(settingsFile);
    const prefix = automatic ? 'last_auto_log_export' : 'last_log_export';
    return { time: Number(prefs[`${prefix}_time`] ?? 0), id: Number(prefs[`${prefix}_id`] ?? 0) };
}

function parseCsv(bytes: Buffer): string[][] {
    const text = bytes.toString('utf8');
    const field = /("(?:[^"]|"")*"|[^,"\r\n]*)(,|\r\n|[\r\n]|$)/gy;
    const rows: string[][] = [];
    let row: string[] = [];
    while (field.lastIndex < text.length) {
        const offset = field.lastIndex;
        const match = field.exec(text);
        assert(match && field.lastIndex > offset, `Invalid CSV field at byte ${offset}`);
        const [, value, separator] = match;
        row.push(value.startsWith('"') ? value.slice(1, -1).replaceAll('""', '"') : value);
        if (separator !== ',' || field.lastIndex === text.length) {
            if (separator === ',') row.push('');
            rows.push(row);
            row = [];
        }
    }
    return rows;
}

function expectCsvMeasurements(rows: string[][], multiplier = 1) {
    expect(rows).toHaveLength(2);
    expect(rows[0].slice(0, 2)).toEqual(rows[1].slice(0, 2));
    expect(rows.map((row) => row.slice(3, 9))).toEqual([
        ['72', '28.7', '83.7', '4.011', '-120000', '2100000'],
        ['71', '29.1', '84.4', '4.007', '-140000', '2070000'],
    ]);
    expect(Number(rows[0][9])).toBeCloseTo(-0.48132 * multiplier, 8);
    expect(Number(rows[1][9])).toBeCloseTo(-0.56098 * multiplier, 8);
    expect(rows.map((row) => parseExactJson(row[10]))).toEqual(currentRecords.map((row) => row.powerMonitors));
    expect(rows.map((row) => row.slice(11))).toEqual([
        ['', currentRecords[0].currentSource, String(multiplier), String(-120000 * multiplier)],
        ['suspect', currentRecords[1].currentSource, String(multiplier), String(-140000 * multiplier)],
    ]);
}

describe('Manual history export format and scope', () => {
    for (const format of ['CSV', 'JSON']) {
        it(`uses ${format} for append and every new-file scope through DocumentsUI`, async () => {
            await cleanScenario();
            await seedBackupData(componentHistoryTime);
            const lastRow = (await readLogRows()).at(-1)!;
            const lastExported = { time: componentHistoryTime, id: lastRow._id };
            const filename = `manual-append.${format.toLowerCase()}`;
            const metadata = { note: 'older history retained outside the current database' };
            const predictor = { averageDischarge: 456_789, stateVersion: 2 };
            const original = Buffer.from(
                format === 'JSON'
                    ? JSON.stringify({ version: 2, logs: [oldRecord], predictor, metadata })
                    : `${csvHeader}\r\n${oldCsvRow}\r\n`,
            );
            await pushSharedFile(filename, original);
            await launchApplication('history');
            await completeOnboarding();
            const before = await watermark();

            await openExport(format);
            await clickText('Everything');
            await browser.waitUntil(
                async () =>
                    ['com.android.documentsui', 'com.google.android.documentsui'].includes(
                        await browser.getCurrentPackage(),
                    ),
                { timeout: 20_000 },
            );
            if (await browser.isKeyboardShown()) {
                await browser.hideKeyboard();
                await browser.waitUntil(async () => !(await browser.isKeyboardShown()), { timeout: 20_000 });
            }
            // Back first leaves nested fixture folders; exit the picker without saving.
            let parentFolders = 0;
            while (
                ['com.android.documentsui', 'com.google.android.documentsui'].includes(
                    await browser.getCurrentPackage(),
                )
            ) {
                expect(parentFolders++).toBeLessThan(4);
                await browser.back();
            }
            expect(await browser.getCurrentPackage()).toBe(appId);
            expect(await watermark()).toEqual(before);

            await openExport(format);
            await chooseImportFile('Append to an existing file', filename);
            await exported(lastExported);
            const appended = await pullSharedFile(filename);
            if (format === 'JSON') {
                const document = parseExactJson(appended.toString('utf8'));
                expect(document.version).toBe(5);
                expect(document.logs).toEqual([oldRecord, ...currentRecords]);
                expect(document.predictor).toEqual(predictor);
                expect(document.metadata).toEqual(metadata);
            } else {
                const [oldHeader, oldRow] = parseCsv(original);
                const [header, retained, ...rows] = parseCsv(appended);
                expect(header).toEqual([...oldHeader, ...csvHistoryColumns]);
                expect(retained).toEqual([...oldRow, ...csvHistoryColumns.map(() => '')]);
                expectCsvMeasurements(rows);
            }

            await openExport(format);
            await chooseImportFile('Append to an existing file', filename);
            await exported(lastExported);
            expect(await pullSharedFile(filename)).toEqual(appended);

            // The default selected range is the last 24 hours; seeded records are historical.
            for (const [action, count] of [
                ['Export selected range', 0],
                ['Everything', 2],
                ['From last export', 0],
            ] as const) {
                const output = `manual-${action.replaceAll(' ', '-').toLowerCase()}.${format.toLowerCase()}`;
                await openExport(format);
                await clickText(action);
                await saveBackupThroughFilePicker(output);
                await exported(lastExported);
                const bytes = await pullSharedFile(output);
                if (format === 'JSON') {
                    const document = parseExactJson(bytes.toString('utf8'));
                    expect(document.version).toBe(5);
                    expect(document.logs).toEqual(count ? currentRecords : []);
                } else {
                    const [header, ...rows] = parseCsv(bytes);
                    expect(header[7]).toContain('µA');
                    expect(header.slice(10)).toEqual(csvHistoryColumns);
                    expect(rows).toHaveLength(count);
                    if (count) expectCsvMeasurements(rows);
                }
            }
        });
    }
});

describe('Configured automatic history append', () => {
    it('reschedules after each alarm, migrates a localized CSV and exports later IDs at the same time', async () => {
        await cleanInstallCurrent();
        await helperProbe('Storage', 'seedPortableSettings', {
            fixture: Buffer.from(JSON.stringify({ battery_current_multiplier: '-1' })).toString('base64url'),
        });
        await helperProbe('Storage', 'seedEmptyHistory');
        await launchApplication('settings', 'settings:advanced');
        await completeOnboarding();
        await clickText('Periodically save new logs to a folder');
        await chooseAutomaticExportFolder();
        await clickText('Create a new file');
        await clickText('Append new logs to the existing file');
        await clickText('Okay');

        const files = await browser.waitUntil(
            async () => {
                const prefs = await readLivePreferences(settingsFile);
                const scheduled =
                    prefs.auto_log_export_mode === 'append' && Number(prefs.next_auto_log_export_time) > 0;
                if (!scheduled) return false;
                const names = (await shell('ls', [directory]))
                    .trim()
                    .split('\n')
                    .filter((name) => name.endsWith('.csv'));
                return names.length && (await pullSharedFile(names[0])).length ? names : false;
            },
            { timeout: 20_000, timeoutMsg: 'Automatic export setup did not complete its initial run' },
        );
        expect(files).toHaveLength(1);
        const [filename] = files;
        expect(parseCsv(await pullSharedFile(filename))).toHaveLength(1);
        const oldHeader = [
            'data',
            'godzina',
            'stan',
            'poziom_naładowania',
            'stopnie_celsjusza',
            'stopnie_fahrenheita',
            'wolty',
        ];
        const oldRow = ['13.09.2020', '14:26:40', 'Rozładowywanie', '62', '26.4', '79.5', '4.050'];
        await pushSharedFile(filename, Buffer.from(`${oldHeader.join(',')}\n${oldRow.join(',')}\n`));
        const before = await watermark(true);
        expect(before).toEqual({ time: 0, id: 0 });

        await helperProbe('Storage', 'fireExportAlarm');
        const migrated = await pullSharedFile(filename);
        const [header, retained, ...pending] = parseCsv(migrated);
        expect(header.slice(0, 7)).toEqual(oldHeader);
        expect(header.slice(7)).toEqual([
            'Battery current (µA)',
            'Remaining charge (µAh)',
            'Battery power (W)',
            ...csvHistoryColumns,
        ]);
        expect(retained).toEqual([...oldRow, '', '', '', ...csvHistoryColumns.map(() => '')]);
        expect(pending).toEqual([]);
        expect(await watermark(true)).toEqual(before);
        await helperProbe('Storage', 'fireExportAlarm');
        expect(await pullSharedFile(filename)).toEqual(migrated);

        await helperProbe('Storage', 'seedComponentHistory', { componentHistoryTime, firstComponentRecordOnly: true });
        const firstRow = (await readLogRows()).at(-1)!;
        await helperProbe('Storage', 'fireExportAlarm');
        expect(await watermark(true)).toEqual({ time: componentHistoryTime, id: firstRow._id });

        await helperProbe('Storage', 'appendComponentHistory', { componentHistoryTime });
        const lastRow = (await readLogRows()).at(-1)!;
        expect(lastRow._id).toBeGreaterThan(firstRow._id);
        const expected = { time: componentHistoryTime, id: lastRow._id };
        await helperProbe('Storage', 'fireExportAlarm');
        const appended = await pullSharedFile(filename);
        const [appendedHeader, appendedOldRow, ...rows] = parseCsv(appended);
        expect(appendedHeader).toEqual(header);
        expect(appendedOldRow).toEqual(retained);
        expectCsvMeasurements(rows, -1);
        expect(await watermark(true)).toEqual(expected);

        await helperProbe('Storage', 'fireExportAlarm');
        expect(await pullSharedFile(filename)).toEqual(appended);
        expect(await watermark(true)).toEqual(expected);
    });
});
