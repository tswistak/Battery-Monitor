/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program. If not, see <https://www.gnu.org/licenses/>.
*/
export const fixtureRail = 'Fixture rail, "GPU"';

export function expectedComponentHistory(time: number) {
    const firstRail = {
        type: 1,
        name: fixtureRail,
        segment: 'fixture-rail',
        energyMicroJoules: 9_007_199_254_740_993n,
        sourceElapsedMillis: 10_000,
        sourceTimeMillis: time - 3_000,
    };
    const firstSubsystem = {
        type: 0,
        name: 'Fixture radio',
        segment: 'fixture-radio',
        energyMicroJoules: 0,
        sourceElapsedMillis: 10_000,
        sourceTimeMillis: time - 3_000,
    };
    const laterRail = {
        ...firstRail,
        energyMicroJoules: 9_007_199_254_980_993n,
        sourceElapsedMillis: 12_000,
        sourceTimeMillis: time - 1_000,
        intervalMillis: 2_000,
        intervalMicroJoules: 240_000,
    };
    return [
        {
            status: 3,
            charge: 72,
            time,
            temperature: 287,
            voltage: 4011,
            currentMicroAmps: -120_000,
            currentSource: 'BatteryManager / BATTERY_PROPERTY_CURRENT_NOW',
            currentMultiplier: 1,
            currentMultiplierAutomatic: true,
            remainingChargeMicroampHours: 2_100_000,
            powerMonitors: [firstSubsystem, firstRail],
        },
        {
            status: 3,
            charge: 71,
            time,
            temperature: 291,
            voltage: 4007,
            currentMicroAmps: -140_000,
            currentSource: '/sys/class/power_supply/battery/current_now',
            currentMultiplier: -10,
            currentMultiplierAutomatic: false,
            remainingChargeMicroampHours: 2_070_000,
            remainingChargeWarning: true,
            powerMonitors: [laterRail],
        },
    ];
}

export function parseExactJson(text: string) {
    return JSON.parse(text, (_key, value, context?: { source: string }) => {
        if (typeof value === 'number' && Number.isInteger(value) && !Number.isSafeInteger(value)) {
            if (!context?.source) throw new Error('JSON integer source text is unavailable.');
            return BigInt(context.source);
        }
        return value;
    });
}
