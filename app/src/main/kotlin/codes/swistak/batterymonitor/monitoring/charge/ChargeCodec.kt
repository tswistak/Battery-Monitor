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
*/
package codes.swistak.batterymonitor.monitoring.charge

import org.json.JSONArray
import org.json.JSONObject

internal object ChargeCodec {
    private const val MAX_SOURCE_LENGTH = 512
    private const val MAX_ID_LENGTH = 64
    private const val MAX_BACKUP_LENGTH = 8192
    private const val MAX_LOCAL_LENGTH = 65536
    private const val REPRESENTATIVES = 3

    fun session(value: ChargeSession): JSONObject = JSONObject()
        .put("id", value.id)
        .put("source", value.source)
        .put("charging", value.charging)
        .put("trend", value.trend.name)
        .put(
            "readings",
            JSONArray().apply {
                for ((percent, uah, time) in value.representatives) put(JSONArray(listOf(percent, uah, time)))
            },
        )

    fun session(json: JSONObject): ChargeSession {
        val points = json.getJSONArray("readings")
        require(points.length() == REPRESENTATIVES)
        val result = ChargeSession(
            json.getString("id"),
            json.getString("source"),
            json.getBoolean("charging"),
            ChargeTrend.valueOf(json.getString("trend")),
            List(REPRESENTATIVES) { i ->
                val row = points.getJSONArray(i)
                ChargePoint(row.getInt(0), row.getLong(1), row.getLong(2)).also {
                    require(it.percent in 0..100 && it.uah >= 0 && it.time > 0)
                }
            },
        )
        require(result.source.length in 1..MAX_SOURCE_LENGTH && result.id.length in 1..MAX_ID_LENGTH)
        require(result.trend != ChargeTrend.INSUFFICIENT_DATA)
        val representatives = result.representatives
        require(
            representatives.zipWithNext().all { (a, b) ->
                a.time <= b.time && a.percent != b.percent && (a.percent < b.percent) == result.charging
            },
        )
        if (result.trend == ChargeTrend.FROZEN) {
            val range = representatives.maxOf { it.uah } - representatives.minOf { it.uah }
            require(range <= ChargeTrendEvaluator.NOISE_UAH)
        } else {
            val increasing = result.charging == (result.trend == ChargeTrend.CONSISTENT)
            require(representatives.zipWithNext().all { (a, b) -> a.uah != b.uah && (a.uah < b.uah) == increasing })
        }
        return result
    }

    fun encode(state: ChargePolicy, backup: Boolean = false): String = with(state) {
        JSONObject()
            .put("version", 1)
            .put("source", source)
            .put("evidence", evidence?.let(::session))
            .put("charging", charging)
            .put("discharging", discharging)
            .put("counted", JSONArray(counted.toList()))
            .put("consistent", consistent)
            .put("hidden", JSONArray(hidden.map { it.name }))
            .put("forced", JSONArray(forced.map { it.name }))
            .put("fallback", fallback)
            .put("notifyHidden", notifyHidden && (!backup || hidden.isNotEmpty()))
            .put("recovered", recovered)
            .apply {
                if (!backup) put("firstFrozen", firstFrozen)
                if (!backup) put(
                    "widgets",
                    JSONObject().apply {
                        for ((key, decision) in widgets) put(key.toString(), decision.name)
                    },
                )
            }.toString()
    }

    fun decode(encoded: String, backup: Boolean = false): ChargePolicy {
        require(encoded.length <= if (backup) MAX_BACKUP_LENGTH else MAX_LOCAL_LENGTH)
        val obj = JSONObject(encoded)
        require(obj.getInt("version") == 1)
        fun displays(key: String) = obj.getJSONArray(key).let { values ->
            List(values.length()) { ChargeDisplay.valueOf(values.getString(it)) }.toSet()
        }
        val state = ChargePolicy(
            source = if (obj.has("source")) obj.getString("source") else null,
            evidence = obj.optJSONObject("evidence")?.let(::session),
            charging = obj.getInt("charging"),
            discharging = obj.getInt("discharging"),
            counted = obj.getJSONArray("counted").let { ids ->
                require(ids.length() <= 4)
                List(ids.length()) { ids.getString(it).also { id -> require(id.length in 1..MAX_ID_LENGTH) } }.toSet()
            },
            consistent = obj.getBoolean("consistent"),
            hidden = displays("hidden"),
            forced = displays("forced"),
            fallback = obj.getBoolean("fallback"),
            widgets = if (backup) emptyMap() else obj.getJSONObject("widgets").let { map ->
                map.keys().asSequence().associate { it.toInt() to WidgetDecision.valueOf(map.getString(it)) }
            },
            notifyHidden = obj.getBoolean("notifyHidden"),
            recovered = obj.getBoolean("recovered"),
            firstFrozen = if (!backup && obj.has("firstFrozen")) obj.getString("firstFrozen") else null,
        )
        return validate(state)
    }

    private fun validate(state: ChargePolicy): ChargePolicy {
        require(state.source == null || state.source.length in 1..MAX_SOURCE_LENGTH)
        require(state.charging in 0..2 && state.discharging in 0..2)
        require(state.counted.size == state.charging + state.discharging)
        require(!state.consistent || !state.unreliable)
        require(state.recovered == (state.charging == 2 && state.discharging == 2))
        state.firstFrozen?.let {
            require(it.length in 1..MAX_ID_LENGTH && it != state.evidence?.id && !state.consistent)
        }
        state.evidence?.let {
            require(!state.recovered && it.source == state.source)
            require(it.trend == ChargeTrend.SUSPECT || it.trend == ChargeTrend.FROZEN)
        }
        return state
    }
}
