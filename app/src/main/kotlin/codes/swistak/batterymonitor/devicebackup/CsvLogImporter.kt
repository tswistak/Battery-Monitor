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
package codes.swistak.batterymonitor.devicebackup

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.logs.LogDatabase
import codes.swistak.batterymonitor.logs.LogExport
import codes.swistak.batterymonitor.logs.LogRecord
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.nio.charset.StandardCharsets
import java.text.DateFormat
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt
import android.text.format.DateFormat as AndroidDateFormat

internal object CsvLogImporter {
    internal const val LEGACY_COLUMN_COUNT = 7
    internal const val MEASUREMENT_COLUMN_COUNT = 10
    internal const val COMPONENT_COLUMN_COUNT = 11

    internal const val RELIABILITY_COLUMN_COUNT = 12
    internal const val RELIABILITY_HEADER = "remaining_charge_reliability_v1"

    internal const val COMPONENT_HEADER = "power_monitors_v1"

    private const val SOURCE_INDEX = RELIABILITY_COLUMN_COUNT
    private const val MULTIPLIER_INDEX = SOURCE_INDEX + 1
    private const val CORRECTED_INDEX = MULTIPLIER_INDEX + 1
    internal const val CORRECTED_COLUMN_COUNT = CORRECTED_INDEX + 1
    internal val extendedColumns = listOf(
        COMPONENT_HEADER,
        RELIABILITY_HEADER,
        "current_source_v1",
        "current_multiplier_v1",
        "corrected_current_ua_v1",
    )

    internal const val MAX_ROW_CHARS = 64 * 1024 + 2 * PowerMonitorBackup.MAX_PAYLOAD_CHARS

    private val supportedLocaleTags = listOf(
        "en",
        "en-US",
        "ar",
        "cs",
        "da",
        "de",
        "el",
        "es",
        "es-US",
        "fa",
        "fi",
        "fr",
        "hi",
        "hu",
        "id",
        "it",
        "he",
        "ja",
        "ko",
        "lt",
        "nb",
        "nl",
        "pl",
        "pt",
        "pt-BR",
        "ro",
        "ru",
        "sk",
        "sl",
        "sr",
        "sv",
        "th",
        "tr",
        "uk",
        "vi",
        "zh-Hans",
        "zh-Hant",
    )

    @Throws(IllegalArgumentException::class, IllegalStateException::class)
    fun importFromReader(context: Context, reader: Reader, logImportMode: LogImportMode): Int {
        val statusCodes = localizedStatusCodes(context)
        var restored = 0
        val records = decodeRecords(
            rows = readCsvRows(reader),
            statusCodeFor = { statusCodes[it.trim()] },
            timestampFor = historyTimestampParser(context),
        ).onEach { restored++ }.iterator()
        if (!records.hasNext()) return 0

        val database = LogDatabase(context)
        try {
            when (logImportMode) {
                LogImportMode.REPLACE -> database.replaceAllLogs(records.asSequence())
                LogImportMode.ADD -> database.addLogs(records.asSequence())
            }
        } finally {
            database.close()
        }
        return restored
    }

    internal fun decodeRecords(
        rows: Sequence<List<String>>,
        statusCodeFor: (String) -> Int?,
        timestampFor: (String, String) -> Long?,
    ): Sequence<LogRecord> {
        val source = rows.filterNot { row -> row.all(String::isBlank) }.iterator()
        require(source.hasNext()) { "The CSV file contains no log header" }
        val header = source.next()
        val columnCount = historyColumnCount(header)
        // Current empty exports contain a header. Importing one must not clear existing history.
        require(source.hasNext() || columnCount >= MEASUREMENT_COLUMN_COUNT) {
            "The CSV file contains no log entries"
        }
        val hasMeasurements = columnCount >= MEASUREMENT_COLUMN_COUNT
        return source.asSequence().mapIndexed { index, fields ->
            val row = normalizeHistoryRow(fields, columnCount, index + 2)
            val statusLabel = row[2]
            val statusCode = sampleStatusCode(statusLabel) ?: statusCodeFor(statusLabel)
                ?: throw IllegalArgumentException("Unknown status in CSV row ${index + 2}")
            val timestamp = timestampFor(row[0].trim(), row[1].trim())
                ?: throw IllegalArgumentException("Invalid timestamp in CSV row ${index + 2}")
            val isBoot = statusCode == LogDatabase.STATUS_BOOT_COMPLETED

            val powerMonitors = if (columnCount >= COMPONENT_COLUMN_COUNT) {
                row[10].takeIf(String::isNotBlank)?.let(PowerMonitorBackup::decode).orEmpty()
            } else emptyList()
            require(!isBoot || powerMonitors.isEmpty()) { "Invalid component readings in boot row" }
            LogRecord(
                status = statusCode,
                charge = if (isBoot || row[3].isBlank()) null
                else row[3].trim().toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid charge in CSV row ${index + 2}"),
                time = timestamp,
                temperature = if (isBoot) null else parseScaledDecimal(
                    row[4],
                    10.0,
                    "temperature",
                    index + 2,
                ),
                voltage = if (isBoot) null else parseScaledDecimal(
                    row[6],
                    1000.0,
                    "voltage",
                    index + 2,
                ),
                currentMicroAmps = if (isBoot || !hasMeasurements) null
                else parseOptionalLong(row[7], "current", index + 2),
                remainingChargeMicroampHours = if (isBoot || !hasMeasurements) null
                else parseOptionalLong(
                    row[8],
                    "remaining charge",
                    index + 2,
                )?.also { require(it >= 0) { "Invalid remaining charge in CSV row ${index + 2}" } },
                powerMonitors = powerMonitors,
                chargeWarning = chargeWarning(row) && !isBoot,
                currentSource = validatedCurrentSource(row).takeUnless { isBoot },
            )
        }
    }

    internal fun historyColumnCount(header: List<String>): Int {
        require(header.size == LEGACY_COLUMN_COUNT || LogExport.hasMeasurementCsvHeader(header)) {
            "Unsupported CSV columns"
        }
        return header.size
    }

    internal fun matchesHistoryHeader(context: Context, header: List<String>): Boolean {
        val fields = header.take(LEGACY_COLUMN_COUNT).mapIndexed { index, value ->
            (if (index == 0) value.removePrefix("\uFEFF") else value).trim().lowercase(Locale.ROOT)
        }
        if (fields.size != LEGACY_COLUMN_COUNT) return false
        val englishAliases = listOf(
            setOf("date"),
            setOf("time"),
            setOf("status"),
            setOf("charge", "charge_percentage"),
            setOf("temperature", "degrees_celsius", "c"),
            setOf("temperature f", "degrees_fahrenheit", "f"),
            setOf("voltage", "volts", "v"),
        )
        return fields.indices.all { fields[it] in englishAliases[it] } || supportedLocaleTags.any { localeTag ->
            fields == LogExport.batteryCsvHeader(localizedContext(context, localeTag))
                .map { it.trim().lowercase(Locale.ROOT) }
        }
    }

    internal fun normalizeHistoryRow(row: List<String>, columnCount: Int, line: Int): List<String> {
        require(row.size >= columnCount && (columnCount < COMPONENT_COLUMN_COUNT || row.size == columnCount)) {
            "Invalid CSV row $line"
        }
        if (row.size == columnCount) return row
        val endOfStatus = row.size - (columnCount - 3)
        return row.take(2) + row.subList(2, endOfStatus).joinToString(",") + row.drop(endOfStatus)
    }

    internal fun validateAppendRow(row: List<String>, line: Int) {
        require(row.take(3).none(String::isBlank)) { "Incomplete CSV row $line" }
        sampleStatusCode(row[2])
        require(row[3].isBlank() || row[3].trim().toIntOrNull() != null) {
            "Invalid charge in CSV row $line"
        }
        for (index in 4..6) {
            require(
                row[index].isBlank() || row[index].trim().toDoubleOrNull()?.isFinite() == true,
            ) {
                "Invalid measurement in CSV row $line"
            }
        }
        if (row.size >= MEASUREMENT_COLUMN_COUNT) {
            parseOptionalLong(row[7], "current", line)
            val charge = parseOptionalLong(row[8], "remaining charge", line)
            require(charge == null || charge >= 0) { "Invalid remaining charge in CSV row $line" }
            require(row[9].isBlank() || row[9].trim().toDoubleOrNull()?.isFinite() == true) {
                "Invalid power in CSV row $line"
            }
        }
        chargeWarning(row)
        validatedCurrentSource(row)
        if (row.size >= COMPONENT_COLUMN_COUNT && row[10].isNotBlank()) {
            PowerMonitorBackup.decode(row[10])
        }
    }

    private fun validatedCurrentSource(row: List<String>): String? {
        if (row.size < CORRECTED_COLUMN_COUNT) return null
        val multiplier = row[MULTIPLIER_INDEX]
        val corrected = row[CORRECTED_INDEX]
        if (multiplier.isNotEmpty() || corrected.isNotEmpty()) {
            val raw = requireNotNull(row[7].trim().toLongOrNull())
            val factor = requireNotNull(multiplier.toIntOrNull())
            require(factor != 0 && corrected == (raw.toBigInteger() * factor.toBigInteger()).toString())
        }
        return row[SOURCE_INDEX].takeIf(String::isNotEmpty)?.let {
            require(row[7].isNotBlank())
            Version5DeviceDataImporter.source(it)
        }
    }

    private fun chargeWarning(row: List<String>): Boolean {
        val value = row.getOrNull(COMPONENT_COLUMN_COUNT).orEmpty()
        if (value.isEmpty()) return false
        require(row[8].isNotBlank())
        if (value != "suspect") {
            val id = java.util.UUID.fromString(value.substringAfter(':'))
            require(value == "pending:$id")
        }
        return value == "suspect"
    }

    private fun sampleStatusCode(label: String): Int? {
        if (!label.startsWith("[sample=")) return null
        val end = label.indexOf(']')
        require(end >= 0) { "Invalid periodic sample status" }
        val code = label.substring(8, end).toIntOrNull()
        require(code != null && code in 200..299 && code % 10 in 0..5 && code / 10 % 10 in 0..4) {
            "Invalid periodic sample status"
        }
        return code
    }

    @Throws(IOException::class)
    fun <T> withCsvReader(context: Context, uri: Uri, read: (Reader) -> T): T =
        LogExport.withReadableCsv(context, uri) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open CSV source")
            BufferedReader(
                InputStreamReader(
                    BackupImportInputStream(input),
                    StandardCharsets.UTF_8.newDecoder(),
                ),
            ).use(read)
        }

    // Historical CSV labels need each bundled locale; releases ship a universal APK.
    @SuppressLint("AppBundleLocaleChanges")
    private fun localizedStatusCodes(context: Context): Map<String, Int> = buildMap {
        for (localeTag in supportedLocaleTags) {
            val resources = localizedContext(context, localeTag).resources
            val newStatuses = resources.getStringArray(R.array.log_statuses)
            val oldStatuses = resources.getStringArray(R.array.log_statuses_old)
            val pluggedValues = resources.getStringArray(R.array.pluggeds)

            for (status in newStatuses.indices) {
                for (plugged in pluggedValues.indices) {
                    val suffix = if (plugged == 0) "" else " ${pluggedValues[plugged]}"
                    put(
                        newStatuses[status] + suffix,
                        LogDatabase.encodeStatus(status, plugged, LogDatabase.STATUS_NEW),
                    )
                }
            }
            for (status in oldStatuses.indices) {
                if (oldStatuses[status] == newStatuses[status]) continue
                for (plugged in pluggedValues.indices) {
                    val suffix = if (plugged == 0) "" else " ${pluggedValues[plugged]}"
                    put(
                        oldStatuses[status] + suffix,
                        LogDatabase.encodeStatus(status, plugged, LogDatabase.STATUS_OLD),
                    )
                }
            }
            put(
                resources.getString(R.string.status_boot_completed),
                LogDatabase.STATUS_BOOT_COMPLETED,
            )
        }
    }

    // Locale contexts recognize historical timestamps without changing the app locale.
    @SuppressLint("AppBundleLocaleChanges")
    private fun timestampFormats(context: Context): List<DateFormat> {
        val formats = mutableListOf<DateFormat>()
        val seenPatterns = mutableSetOf<String>()
        val localeTags = supportedLocaleTags + listOf(
            context.resources.configuration.locales[0].toLanguageTag(),
            Locale.getDefault().toLanguageTag(),
        )
        for (localeTag in localeTags.distinct()) {
            val locale = Locale.forLanguageTag(localeTag)
            val localeContext = localizedContext(context, localeTag)
            val datePatterns = buildSet {
                (AndroidDateFormat.getDateFormat(localeContext) as? SimpleDateFormat)?.toPattern()
                    ?.let(::add)
                (
                    DateFormat.getDateInstance(
                        DateFormat.SHORT,
                        locale,
                    ) as? SimpleDateFormat
                    )?.toPattern()?.let(::add)
                add("yyyy-MM-dd")
            }
            val baseTimePatterns = setOf(
                AndroidDateFormat.getBestDateTimePattern(locale, "Hms"),
                AndroidDateFormat.getBestDateTimePattern(locale, "hms"),
                "HH:mm:ss",
                "h:mm:ss a",
            )
            val timePatterns =
                baseTimePatterns + baseTimePatterns.map { it.replace("ss", "ss.SSS") }
            for (datePattern in datePatterns) {
                for (timePattern in timePatterns) {
                    val combinedPattern = "$datePattern $timePattern".normalizeTimestampSpaces()
                    val identity = "$localeTag:$combinedPattern"
                    if (seenPatterns.add(identity)) {
                        formats += SimpleDateFormat(combinedPattern, locale).apply {
                            isLenient = false
                        }
                    }
                }
            }
        }
        return formats
    }

    @SuppressLint("AppBundleLocaleChanges")
    private fun localizedContext(context: Context, localeTag: String): Context = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(localeTag))
        },
    )

    internal fun historyTimestampParser(context: Context): (String, String) -> Long? {
        val formats by lazy { timestampFormats(context) }
        var selected: DateFormat? = null
        return { date, time ->
            val value = "${date.trim()} ${time.trim()}".normalizeTimestampSpaces()
            selected?.parseFully(value) ?: formats.firstNotNullOfOrNull { format ->
                format.parseFully(value)?.also { selected = format }
            }
        }
    }

    private fun String.normalizeTimestampSpaces(): String = replace('\u00A0', ' ').replace('\u202F', ' ')

    private fun DateFormat.parseFully(value: String): Long? {
        val position = ParsePosition(0)
        val parsed = parse(value, position) ?: return null
        return if (position.index == value.length) parsed.time else null
    }

    private fun parseOptionalLong(value: String, name: String, row: Int): Long? =
        value.trim().takeIf(String::isNotEmpty)?.let {
            it.toLongOrNull() ?: throw IllegalArgumentException("Invalid $name in CSV row $row")
        }

    private fun parseScaledDecimal(value: String, scale: Double, name: String, row: Int): Int? {
        if (value.isBlank()) return null
        val parsed = value.trim().toDoubleOrNull()
            ?: throw IllegalArgumentException("Invalid $name in CSV row $row")
        require(parsed.isFinite()) { "Invalid $name in CSV row $row" }
        val scaled = parsed * scale
        require(scaled in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble()) {
            "Invalid $name in CSV row $row"
        }
        return scaled.roundToInt()
    }

    internal fun readCsvRows(reader: Reader): Sequence<List<String>> = sequence {
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var afterQuote = false
        var rowLength = 0
        fun endField() {
            require(row.size < 256) { "CSV record has too many fields" }
            row += field.toString()
            field.clear()
            afterQuote = false
        }
        while (true) {
            val next = reader.read()
            if (next == -1) break
            val character = next.toChar()
            if (!quoted && (character == '\n' || character == '\r')) {
                if (rowLength != 0) {
                    endField()
                    if (row.size > 1 || row.any(String::isNotBlank)) yield(row)
                    row = mutableListOf()
                    rowLength = 0
                }
                continue
            }
            require(++rowLength <= MAX_ROW_CHARS) { "CSV record is too large" }
            require(character != '\u0000') { "Invalid character in CSV record" }
            when {
                quoted && character == '"' -> {
                    quoted = false
                    afterQuote = true
                }

                character == '"' && afterQuote -> {
                    field.append('"')
                    quoted = true
                    afterQuote = false
                }

                character == '"' -> {
                    require(field.isEmpty()) { "Unexpected quote in CSV field" }
                    quoted = true
                }

                !quoted && character == ',' -> endField()

                else -> {
                    require(!afterQuote) { "Unexpected text after quoted CSV field" }
                    field.append(character)
                }
            }
        }
        require(!quoted) { "Unterminated quoted CSV field" }
        if (rowLength != 0) {
            endField()
            if (row.size > 1 || row.any(String::isNotBlank)) yield(row)
        }
    }

    internal fun parseCsv(csv: String): List<List<String>> = readCsvRows(csv.reader()).toList()
}
