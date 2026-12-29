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
package codes.swistak.batterymonitor.logs

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.text.BidiFormatter
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.common.DisplayStrings
import codes.swistak.batterymonitor.devicebackup.BackupExportOutputStream
import codes.swistak.batterymonitor.devicebackup.BackupImportInputStream
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.COMPONENT_COLUMN_COUNT
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.CORRECTED_COLUMN_COUNT
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.LEGACY_COLUMN_COUNT
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.MEASUREMENT_COLUMN_COUNT
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.RELIABILITY_COLUMN_COUNT
import codes.swistak.batterymonitor.devicebackup.CsvLogImporter.extendedColumns
import codes.swistak.batterymonitor.devicebackup.PowerMonitorBackup
import codes.swistak.batterymonitor.monitoring.batteryvoltage.BatteryVoltageValidator
import codes.swistak.batterymonitor.settings.processSettings
import java.io.BufferedWriter
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.io.Writer
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt

internal enum class LogExportFormat(val preferenceValue: String, val extension: String) {
    CSV("csv", "csv"),
    JSON("json", "json"),
    ;

    companion object {
        fun fromPreference(value: String?): LogExportFormat = entries.firstOrNull { it.preferenceValue == value } ?: CSV
    }
}

internal object LogExport {
    private val exportLock = ReentrantLock()
    private val watermarkLock = ReentrantLock()

    internal fun <T> withDocumentLock(context: Context, operation: () -> T): T =
        withFileLock(context, "log-export.lock", exportLock, operation)

    internal fun <T> withWatermarkLock(context: Context, operation: () -> T): T =
        withFileLock(context, "log-export-watermarks.lock", watermarkLock, operation)

    private fun <T> withFileLock(context: Context, name: String, lock: ReentrantLock, operation: () -> T): T =
        lock.withLock {
            if (lock.holdCount > 1) return@withLock operation()
            RandomAccessFile(File(context.filesDir, name), "rw").use { file ->
                file.channel.use { channel -> channel.lock().use { operation() } }
            }
        }

    internal fun recoverAppend(context: Context, uri: Uri) {
        JsonLogAppend.recover(context, uri)
        AppendReplacement.recover(context, uri, csvRecoveryCopy(context, uri))
    }

    fun appendJson(
        context: Context,
        uri: Uri,
        records: Sequence<LogRecord>,
        watermark: () -> AppendWatermark? = { null },
    ) = withDocumentLock(context) {
        recoverAppend(context, uri)
        JsonLogAppend.append(context, uri, records, watermark)
    }

    internal fun hasMeasurementCsvHeader(columns: List<String>): Boolean {
        val supported = when (columns.size) {
            MEASUREMENT_COLUMN_COUNT, COMPONENT_COLUMN_COUNT, RELIABILITY_COLUMN_COUNT,
            CORRECTED_COLUMN_COUNT,
            -> true

            else -> false
        }
        if (!supported ||
            columns.drop(MEASUREMENT_COLUMN_COUNT) != extendedColumns.take(columns.size - MEASUREMENT_COLUMN_COUNT)
        ) {
            return false
        }
        return columns[7].contains("µA") && columns[8].contains("µAh") && columns[9].contains("W")
    }

    internal fun batteryCsvHeader(context: Context): List<String> = listOf(
        R.string.date,
        R.string.time,
        R.string.status,
        R.string.charge,
        R.string.temperature,
        R.string.temperature_f,
        R.string.voltage,
    ).map(context::getString)

    private fun measurementColumns(context: Context): List<String> = listOf(
        R.string.pref_cat_battery_current_main to "µA",
        R.string.remaining_charge to "µAh",
        R.string.battery_power to "W",
    ).map { (label, unit) ->
        context.getString(
            R.string.log_csv_column_with_unit,
            context.getString(label),
            BidiFormatter.getInstance(context.resources.configuration.locales[0]).unicodeWrap(unit),
        )
    }

    internal fun suspectSessions(context: Context): Set<String> {
        val database = LogDatabase(context)
        return try {
            database.suspectSessions()
        } finally {
            database.close()
        }
    }

    fun appendCsv(
        context: Context,
        uri: Uri,
        records: Sequence<LogRecord>,
        watermark: () -> AppendWatermark? = { null },
    ) = withDocumentLock(context) {
        recoverAppend(context, uri)
        val original = csvRecoveryCopy(context, uri)
        val directory = requireNotNull(original.parentFile)
        check(directory.isDirectory || directory.mkdirs()) { "Could not create export recovery directory" }
        val reading = File(directory, "csv.read")
        val prepared = File(directory, "csv.prepared")
        try {
            csvInput(context, uri).use { input ->
                FileOutputStream(reading).use { output ->
                    BackupImportInputStream(input).copyTo(output)
                    output.fd.sync()
                }
            }
            if (!prepareCsvAppend(context, reading, prepared, records)) return@withDocumentLock
            AppendReplacement.install(context, uri, reading, original, prepared, watermark())
        } finally {
            reading.delete()
            prepared.delete()
        }
    }

    private fun prepareCsvAppend(
        context: Context,
        original: File,
        prepared: File,
        records: Sequence<LogRecord>,
    ): Boolean = InputStreamReader(
        original.inputStream(),
        StandardCharsets.UTF_8.newDecoder(),
    ).buffered().use { reader ->
        val existing = CsvLogImporter.readCsvRows(reader).iterator()
        val empty = original.length() == 0L
        val header = if (empty) emptyList() else csvHeader(context, existing)
        val columnCount = if (empty) 0 else CsvLogImporter.historyColumnCount(header)
        val pending = records.iterator()
        val suspects = if (columnCount >= RELIABILITY_COLUMN_COUNT) suspectSessions(context) else emptySet()
        val current = columnCount == CORRECTED_COLUMN_COUNT && suspects.isEmpty()
        val timestampFor = CsvLogImporter.historyTimestampParser(context)
        if (current) {
            validateCsvRows(existing, columnCount, timestampFor) {}
            if (!pending.hasNext()) return@use false
        }
        FileOutputStream(prepared).use writeFile@{ file ->
            val output = BackupExportOutputStream(file)
            when {
                current -> {
                    copyCsvForAppend(original, output)
                }

                !empty -> {
                    val changed = upgradeCsvRows(context, output, header, existing, suspects)
                    if (!changed && !pending.hasNext()) return@use false
                }
            }
            writeCsv(context, output, pending.asSequence(), includeHeader = empty)
            file.fd.sync()
        }
        true
    }

    private fun csvHeader(context: Context, existing: Iterator<List<String>>): List<String> {
        require(existing.hasNext()) { "Missing CSV history header" }
        val header = existing.next()
        require(CsvLogImporter.matchesHistoryHeader(context, header)) { "Unrecognized CSV history header" }
        return header
    }

    private fun copyCsvForAppend(original: File, output: OutputStream) {
        original.inputStream().use { it.copyTo(output) }
        RandomAccessFile(original, "r").use { source ->
            source.seek(source.length() - 1)
            if (source.read() !in listOf('\r'.code, '\n'.code)) {
                output.write("\r\n".toByteArray(StandardCharsets.UTF_8))
            }
        }
    }

    private fun upgradeCsvRows(
        context: Context,
        output: OutputStream,
        header: List<String>,
        existing: Iterator<List<String>>,
        suspects: Set<String>,
    ): Boolean {
        val columnCount = CsvLogImporter.historyColumnCount(header)
        val timestampFor = CsvLogImporter.historyTimestampParser(context)
        val writer = OutputStreamWriter(output, StandardCharsets.UTF_8).buffered()
        val legacy = columnCount == LEGACY_COLUMN_COUNT
        val newHeaders = if (legacy) measurementColumns(context) else emptyList()
        val newFields = List(CORRECTED_COLUMN_COUNT - columnCount) { "" }
        val suffix = extendedColumns.takeLast(newFields.size)
        writer.writeCsvRow(header + newHeaders + suffix)
        var corrected = false
        validateCsvRows(existing, columnCount, timestampFor) { row ->
            if (row.getOrNull(COMPONENT_COLUMN_COUNT)?.removePrefix("pending:") in suspects) {
                corrected = true
                writer.writeCsvRow(
                    (row + newFields).toMutableList().apply {
                        set(COMPONENT_COLUMN_COUNT, "suspect")
                    },
                )
            } else writer.writeCsvRow(row + newFields)
        }
        writer.flush()
        return columnCount != CORRECTED_COLUMN_COUNT || corrected
    }

    private inline fun validateCsvRows(
        rows: Iterator<List<String>>,
        columnCount: Int,
        timestampFor: (String, String) -> Long?,
        accept: (List<String>) -> Unit,
    ) {
        var line = 2
        for (fields in rows) {
            val row = CsvLogImporter.normalizeHistoryRow(fields, columnCount, line)
            CsvLogImporter.validateAppendRow(row, line)
            require(timestampFor(row[0], row[1]) != null) { "Invalid timestamp in CSV row $line" }
            accept(row)
            line++
        }
    }

    internal fun <T> withReadableCsv(context: Context, uri: Uri, read: () -> T): T = withDocumentLock(context) {
        val original = csvRecoveryCopy(context, uri)
        if (original.exists()) {
            throw csvRecoveryException(
                context,
                original,
                IllegalStateException("CSV history replacement is incomplete"),
            )
        }
        read()
    }

    private fun csvRecoveryCopy(context: Context, uri: Uri): File =
        File(context.filesDir, "export-recovery/${exportRecoveryKey(uri)}.csv-original")

    private fun csvInput(context: Context, uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: error("Could not read append target")

    private fun csvRecoveryException(context: Context, original: File, failure: Exception) = LogExportRecoveryException(
        context.getString(R.string.log_export_recovery_required, original.name),
        failure,
    )

    internal fun documentMatches(context: Context, uri: Uri, source: File): Boolean {
        DataInputStream(csvInput(context, uri)).use { actual ->
            source.inputStream().use { expected ->
                val expectedBytes = ByteArray(DEFAULT_BUFFER_SIZE)
                val actualBytes = ByteArray(DEFAULT_BUFFER_SIZE)
                var count = expected.read(expectedBytes)
                while (count != -1) {
                    try {
                        actual.readFully(actualBytes, 0, count)
                    } catch (_: EOFException) {
                        return false
                    }
                    for (index in 0 until count) {
                        if (actualBytes[index] != expectedBytes[index]) return false
                    }
                    count = expected.read(expectedBytes)
                }
                return actual.read() == -1
            }
        }
    }

    fun fileName(format: LogExportFormat, timestamp: Long = System.currentTimeMillis()): String {
        val formattedTime = SimpleDateFormat(
            "yyyy-MM-dd-HHmmss-SSS",
            Locale.getDefault(),
        ).format(Date(timestamp))
        return "${fileNamePrefix()}-$formattedTime.${format.extension}"
    }

    fun appendFileName(format: LogExportFormat): String = "${fileNamePrefix()}.${format.extension}"

    fun writeCsv(context: Context, output: OutputStream, records: List<LogRecord>, includeHeader: Boolean) =
        writeCsv(context, output, records.asSequence(), includeHeader)

    fun writeCsv(context: Context, output: OutputStream, records: Sequence<LogRecord>, includeHeader: Boolean) {
        val resources = context.resources
        val dateFormat = android.text.format.DateFormat.getDateFormat(context)
        val statuses = resources.getStringArray(R.array.log_statuses)
        val oldStatuses = resources.getStringArray(R.array.log_statuses_old)
        val pluggedValues = resources.getStringArray(R.array.pluggeds)
        val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))

        if (includeHeader) {
            writer.writeCsvRow(
                batteryCsvHeader(context) + measurementColumns(context) + extendedColumns,
            )
        }

        val date = Date()
        val multiplier = context.processSettings().historyCurrentMultiplier()
        for (record in records) {
            date.time = record.time
            val temperature = record.temperature
            val values = listOf(
                dateFormat.format(date),
                DisplayStrings.formatTime(context, date, includeSeconds = true),
                statusLabel(
                    record.status,
                    statuses,
                    oldStatuses,
                    pluggedValues,
                    resources.getString(R.string.status_boot_completed),
                    resources.getString(R.string.status_unknown),
                ),
                record.charge?.toString() ?: "",
                temperature?.let { (it / 10.0).toString() } ?: "",
                temperature?.let { ((it * 9 / 5.0).roundToInt() / 10.0 + 32.0).toString() } ?: "",
                csvVoltageField(record.voltage),
                record.currentMicroAmps?.toString() ?: "",
                record.remainingChargeMicroampHours?.toString() ?: "",
                csvPowerField(record, multiplier),
                record.powerMonitors.takeIf { it.isNotEmpty() }?.let(PowerMonitorBackup::encode)
                    .orEmpty(),
                if (record.chargeWarning) "suspect" else record.chargeSession?.let {
                    "pending:$it"
                }.orEmpty(),
                record.currentSource.orEmpty(),
                if (record.currentMicroAmps != null) multiplier.toString() else "",
                csvCurrentField(record, multiplier),
            )
            writer.writeCsvRow(values)
        }
        writer.flush()
    }

    private fun csvCurrentField(record: LogRecord, multiplier: Int): String = record.currentMicroAmps?.let {
        (it.toBigInteger() * multiplier.toBigInteger()).toString()
    }.orEmpty()

    internal fun csvPowerField(record: LogRecord, currentMultiplier: Int): String =
        HistoryMetric.POWER.value(record)?.let {
            (if (it == 0.0) 0.0 else it * currentMultiplier).toString()
        } ?: ""

    internal fun statusLabel(
        statusCode: Int,
        statuses: Array<String>,
        oldStatuses: Array<String>,
        pluggedValues: Array<String>,
        bootLabel: String,
        unknownLabel: String,
    ): String {
        if (statusCode == LogDatabase.STATUS_BOOT_COMPLETED) return bootLabel
        val decoded = LogDatabase.decodeStatus(statusCode)
        val status = decoded[0]
        val plugged = decoded[1]
        val statusAge = decoded[2]
        val labels = if (statusAge != LogDatabase.STATUS_NEW) oldStatuses else statuses
        val label = labels.getOrElse(status) { unknownLabel }
        val text =
            if (plugged in 1 until pluggedValues.size) "$label ${pluggedValues[plugged]}" else label
        return if (statusAge == LogDatabase.STATUS_SAMPLE) "[sample=$statusCode] $text" else text
    }

    private fun csvField(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\r' || it == '\n' }) return value
        return "\"${value.replace("\"", "\"\"")}\""
    }

    private fun Writer.writeCsvRow(values: List<String>) {
        val record = values.joinToString(",", transform = ::csvField)
        require(record.length <= CsvLogImporter.MAX_ROW_CHARS) { "CSV record is too large" }
        write(record)
        write("\r\n")
    }

    internal fun csvVoltageField(millivolts: Int?): String {
        return millivolts?.takeIf(BatteryVoltageValidator::isValidBroadcastMillivolts)
            ?.let { (it / 1000.0).toString() } ?: ""
    }

    private fun fileNamePrefix(): String {
        val device = sanitizeFileNamePart("${Build.MANUFACTURER}-${Build.MODEL}")
        return "Battery_Monitor-Logs-$device"
    }

    private fun sanitizeFileNamePart(value: String): String =
        value.trim().replace("[^\\p{L}\\p{N}._-]+".toRegex(), "-").replace("-+".toRegex(), "-")
}
