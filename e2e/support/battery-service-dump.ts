import assert from 'node:assert/strict';

export const batteryService = 'codes.swistak.batterymonitor.monitoring.BatteryInfoService';
export const probeArgument = 'bm-probe-v1';
const prefix = 'BM_PROBE_V1 ';

const integers = new Set(
    `currentNowUa currentAverageUa chargeCounterUah energyCounterNwh capacityPct bmStatus
    chargeTimeRemainingMs dischargeTimeRemainingMs stateOfHealthPct cycleCount levelPct status health plugged
    voltageMv temperatureDeciC maxChargingCurrentUa maxChargingVoltageUv chargingStatus chargingPolicy
    selectedCurrentUa selectedAverageUa powerMw remainingUah fullChargeUah designChargeUah chargingProfile
    configuredLimitPct effectiveLimitPct targetPct predictedChargeMs predictedDischargeMs thermalStatus
    powerMonitorCount powerMonitorEnergyUws oemChargeType oemChargerTechnology oemHvCharger oemProtocolType
    oemAdapterPowerW broadcastAgeMs selectedCurrentAgeMs counterAgeMs limitAgeMs`.split(/\s+/),
);
const booleans = new Set(
    `isCharging isPowerSaveMode isDeviceIdleMode isInteractive chargingRestricted limitReached limitPending
    currentInverted counterReliable powerMonitorsAvailable oemFastCharge oemSuperFastCharge`.split(/\s+/),
);
const numbers = new Set(['thermalHeadroom', 'currentScale', 'counterScale']);
const sources = ['battery_manager', 'broadcast', 'sysfs', 'shizuku', 'root', 'shell', 'oem', 'derived', 'unknown'];
const enums = new Map([
    ['currentSource', sources],
    ['counterSource', sources],
    ['oemSource', sources],
    ['targetSource', ['device', 'custom', 'default']],
    ['limitState', ['fixed', 'none', 'unavailable', 'pending']],
]);

function isInt64(value: unknown): value is bigint {
    return typeof value === 'bigint' && BigInt.asIntN(64, value) === value;
}

function validateSample(json: string) {
    assert(Buffer.byteLength(json) <= 8192);
    assert.doesNotMatch(json, /\s/);
    // Preserve 64-bit integers and distinguish integer tokens from floats such as 1.0.
    const sample = JSON.parse(json, (_key, value, context?: { source: string }) =>
        typeof value === 'number' && context && /^-?\d+$/.test(context.source) ? BigInt(context.source) : value,
    );
    assert.deepEqual(Object.keys(sample).sort(), ['ageMs', 'elapsedMs', 'fields', 'seq', 'v']);
    const { v, seq, elapsedMs, ageMs, fields } = sample;
    assert.equal(v, 1n);
    assert(isInt64(seq) && seq >= 0n);
    assert(isInt64(elapsedMs) && elapsedMs >= 0n);
    assert(isInt64(ageMs) && ageMs >= 0n && ageMs <= 15_000n);
    assert(fields && typeof fields === 'object' && !Array.isArray(fields));
    const entries = Object.entries(fields);
    assert(entries.length > 0);
    // The only legal strings are property names and enum values. None contains a colon.
    assert.equal(json.split(':').length - 1, 5 + entries.length, 'Duplicate property');
    for (const [key, value] of entries) {
        if (integers.has(key)) assert(isInt64(value) && (!key.endsWith('AgeMs') || value >= 0n), key);
        else if (booleans.has(key)) assert.equal(typeof value, 'boolean', key);
        else if (numbers.has(key)) assert(isInt64(value) || Number.isFinite(value), key);
        else assert(typeof value === 'string' && enums.get(key)?.includes(value), key);
    }
    return { seq, elapsedMs, ageMs, fields };
}

export function parseBatteryDump(output: string, applicationId: string, pid: string) {
    assert(output.endsWith('\n'), 'Empty or incomplete service dump');
    const lines = output
        .split(/\r?\n/)
        .map((line) => line.replace(/^[ \t]+/, ''))
        .filter(Boolean);
    // Require the app's own reply as well as Android's service header. A header alone
    // can mean a missing client, a crashed process or an interrupted transfer.
    assert.equal(lines.length, 3, 'Expected one running service and one client reply');
    const [header, client, reply] = lines;
    const service = header.match(/^SERVICE (\S+) [0-9a-f]+ pid=([1-9]\d*)(?: user=\d+)?$/);
    assert(service, 'Missing running service header');
    const shortName = batteryService.startsWith(`${applicationId}.`)
        ? batteryService.slice(applicationId.length)
        : batteryService;
    assert.equal(service[1], `${applicationId}/${shortName}`);
    assert.equal(service[2], pid);
    assert.equal(client, 'Client:');
    if (reply === 'nothing to dump') return null;
    assert(reply.startsWith(prefix), 'Unexpected service response');
    return validateSample(reply.slice(prefix.length));
}
