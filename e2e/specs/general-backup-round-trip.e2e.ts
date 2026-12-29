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
import { browser, expect } from '@wdio/globals';
import AdmZip from 'adm-zip';
import { expectedComponentHistory, fixtureRail, parseExactJson } from '../support/component-history.js';
import {
    cleanScenario,
    clearAppData,
    forceStopApp,
    helperProbe,
    pullSharedFile,
    readState,
    seedBackupData,
    shell,
    stopMonitoring,
} from '../support/device.js';
import {
    acknowledgeMessage,
    chooseImportFile,
    chooseReplaceHistory,
    clickText,
    completeOnboarding,
    confirmAllAvailableCategories,
    launchApplication,
    openBackupAndRestoreScreen,
    requireText,
    saveBackupThroughFilePicker,
    textSelector,
} from '../support/ui.js';

describe('Complete general backup round trip', () => {
    beforeEach(async () => {
        await cleanScenario();
    });

    it('restores battery and component history, settings, alarms and predictor data after clearing the app', async () => {
        const time = Number(await shell('date', ['+%s'])) * 1_000 - 3_600_000;
        const expectedHistory = expectedComponentHistory(time);
        const expectedComponents = expectedHistory.flatMap((row) =>
            row.powerMonitors.map((sample) => ({ logCharge: row.charge, ...sample })),
        );
        const expectedSettings = {
            temperature_unit: 'fahrenheit',
            autostart: 'never',
            enable_logging: false,
            max_log_age: '-1',
            ui_brightness: 'Dark',
            charging_target_mode: 'custom',
            custom_charging_target: 87,
            discharging_target: 13,
            battery_current_multiplier: '1',
        };
        const expectedAlarms = [
            { enabled: true, type: 'charge_rises', threshold: '83' },
            { enabled: false, type: 'charge_drops', threshold: '17' },
        ];
        const expectedLogs = expectedHistory.map((row) => ({
            status: row.status,
            charge: row.charge,
            time: row.time,
            temperature: row.temperature,
            voltage: row.voltage,
            current: row.currentMicroAmps,
            current_source: row.currentSource,
            current_multiplier: row.currentMultiplier,
            current_multiplier_auto: row.currentMultiplierAutomatic ? 1 : 0,
            remaining_charge_uah: row.remainingChargeMicroampHours,
            ...(row.remainingChargeWarning ? { charge_warning: 1 } : {}),
        }));
        const expectedPredictor = {
            key_ave_discharge: 456_789,
            key_ave_recharge_ac: 123_456,
            key_ave_recharge_wl: 234_567,
            key_ave_recharge_usb: 345_678,
            key_predictor_state_version: 2,
        };
        await seedBackupData(time);
        await openBackupAndRestoreScreen();

        await clickText('Export general backup');
        await saveBackupThroughFilePicker('current-general.zip');
        await acknowledgeMessage('General backup exported successfully.');

        const bytes = await pullSharedFile('current-general.zip');
        await expect(bytes.length).toBeGreaterThan(0);
        const archive = new AdmZip(bytes);
        await expect(
            archive
                .getEntries()
                .map((entry) => entry.entryName)
                .sort(),
        ).toEqual(['alarms.json', 'device-specific.json', 'metadata.json', 'settings.json']);
        await expect(JSON.parse(archive.readAsText('metadata.json'))).toEqual({
            version: 1,
            files: ['settings.json', 'alarms.json', 'device-specific.json'],
        });
        await expect(JSON.parse(archive.readAsText('settings.json')).settings).toMatchObject(expectedSettings);
        await expect(JSON.parse(archive.readAsText('alarms.json')).alarms).toEqual(expectedAlarms);
        const data = parseExactJson(archive.readAsText('device-specific.json'));
        await expect(data.version).toBe(5);
        await expect(data.logs).toEqual(expectedHistory);
        await expect(data.predictor).toEqual({
            averageDischarge: 456_789,
            averageRechargeAc: 123_456,
            averageRechargeWireless: 234_567,
            averageRechargeUsb: 345_678,
            stateVersion: 2,
        });

        await clearAppData();
        const cleared = await readState();
        await expect(cleared.alarms).toEqual([]);
        await expect(cleared.logs).toEqual([]);
        await expect(await pullSharedFile('current-general.zip')).toEqual(bytes);
        await stopMonitoring();
        await openBackupAndRestoreScreen();
        await chooseImportFile('Import general backup', 'current-general.zip');
        await confirmAllAvailableCategories();
        await chooseReplaceHistory();
        await acknowledgeMessage('General backup imported successfully.');

        const restored = await readState();
        await expect(restored.settings).toMatchObject(expectedSettings);
        await expect(restored.alarms).toEqual(expectedAlarms);
        await expect(restored.logs).toEqual(expectedLogs);
        await expect(restored.predictor).toMatchObject(expectedPredictor);

        await forceStopApp();
        await openBackupAndRestoreScreen();
        const restarted = await readState();
        await expect(restarted.settings).toMatchObject(expectedSettings);
        await expect(restarted.alarms).toEqual(expectedAlarms);
        await expect(restarted.logs).toEqual(expectedLogs);
        await expect(restarted.predictor).toMatchObject(expectedPredictor);

        const restoredComponents = await helperProbe('Storage', 'readComponentHistory');
        expect(parseExactJson(restoredComponents.componentHistoryJson)).toEqual(expectedComponents);

        await launchApplication('history');
        await completeOnboarding();
        await clickText('Charts');
        await clickText('Components');
        await clickText(fixtureRail);
        await clickText('Cancel');
        const chartTitle = `${fixtureRail} · Average power`;
        await expect(browser.$(textSelector(chartTitle))).not.toBeDisplayed();
        await clickText('Components');
        await clickText(fixtureRail);
        await clickText('Apply');
        await requireText(chartTitle);
    });
});
