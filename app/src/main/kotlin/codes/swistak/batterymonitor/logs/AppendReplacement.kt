/*
    Copyright (c) 2026 Tomasz Świstak <tomasz@swistak.codes>
    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.
*/
package codes.swistak.batterymonitor.logs

import android.content.Context
import android.net.Uri
import android.util.Log
import codes.swistak.batterymonitor.R
import codes.swistak.batterymonitor.settings.SettingsContract
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal enum class AppendWatermarkStore(val timeKey: String, val idKey: String) {
    MANUAL(
        SettingsContract.KEY_LAST_LOG_EXPORT_TIME,
        SettingsContract.KEY_LAST_LOG_EXPORT_ID,
    ),
    AUTOMATIC(
        SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_TIME,
        SettingsContract.KEY_LAST_AUTO_LOG_EXPORT_ID,
    ),
}

internal data class AppendWatermark(val store: AppendWatermarkStore, val key: HistoryKey)

internal object AppendReplacement {
    private const val DIGEST_BYTES = 32

    fun install(
        context: Context,
        uri: Uri,
        stagedOriginal: File,
        original: File,
        prepared: File,
        watermark: AppendWatermark?,
    ) {
        val receipt = original.receipt()
        if (watermark != null) {
            val length = prepared.length()
            val digest = prepared.inputStream().use { requireNotNull(it.digestOfLength(length)) }
            FileOutputStream(receipt).use { output ->
                val data = DataOutputStream(output)
                data.writeUTF(watermark.store.name)
                data.writeLong(watermark.key.time)
                data.writeLong(watermark.key.id)
                data.writeLong(length)
                data.write(digest)
                data.flush()
                output.fd.sync()
            }
        } else {
            check(!receipt.exists() || receipt.delete()) { "Could not remove the previous export receipt" }
        }
        check(stagedOriginal.renameTo(original)) { "Could not preserve the original history" }
        try {
            replace(context, uri, prepared)
        } catch (failure: Exception) {
            try {
                recover(context, uri, original, acceptReplacement = false)
            } catch (recoveryFailure: Exception) {
                recoveryFailure.addSuppressed(failure)
                throw recoveryFailure
            }
            throw failure
        }
        finish(context, uri, original, watermark)
    }

    fun recover(context: Context, uri: Uri, original: File, acceptReplacement: Boolean = true) {
        if (!original.exists()) return
        val watermark = try {
            if (acceptReplacement) readMatchingReceipt(context, uri, original.receipt()) else null
        } catch (failure: Exception) {
            recoveryFailure(context, uri, original, failure)
        }
        if (watermark == null) {
            try {
                if (!LogExport.documentMatches(context, uri, original)) replace(
                    context,
                    uri,
                    original,
                )
            } catch (failure: Exception) {
                recoveryFailure(context, uri, original, failure)
            }
        }
        finish(context, uri, original, watermark)
    }

    private fun finish(context: Context, uri: Uri, original: File, watermark: AppendWatermark?) {
        try {
            watermark?.let {
                LogExport.withWatermarkLock(context) {
                    context.getSharedPreferences(
                        SettingsContract.SETTINGS_FILE,
                        Context.MODE_PRIVATE,
                    ).saveExportWatermark(
                        it.store.timeKey,
                        it.store.idKey,
                        it.key,
                        retryEqual = true,
                    )
                }
            }
            check(original.delete()) { "Could not finish replacing the history document" }
            original.receipt().delete()
        } catch (failure: Exception) {
            recoveryFailure(context, uri, original, failure)
        }
    }

    private fun readMatchingReceipt(context: Context, uri: Uri, receipt: File): AppendWatermark? {
        if (!receipt.isFile) return null
        val expected = try {
            DataInputStream(receipt.inputStream()).use { input ->
                val store = AppendWatermarkStore.valueOf(input.readUTF())
                val key = HistoryKey(input.readLong(), input.readLong())
                val length = input.readLong()
                val digest = ByteArray(DIGEST_BYTES).also(input::readFully)
                require(length in 0..JsonLogAppend.MAX_BYTES.toLong() && input.read() == -1)
                Triple(AppendWatermark(store, key), length, digest)
            }
        } catch (_: IOException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val (watermark, length, digest) = expected
        val actual = checkNotNull(context.contentResolver.openInputStream(uri)) {
            "Could not read the interrupted history replacement"
        }.use { it.digestOfLength(length) }
        return watermark.takeIf { actual != null && digest.contentEquals(actual) }
    }

    private fun File.receipt(): File = File(parentFile, "$name.receipt")

    private fun InputStream.digestOfLength(length: Long): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            val count = read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) return null
            digest.update(buffer, 0, count)
            remaining -= count
        }
        return if (read() == -1) digest.digest() else null
    }

    private fun replace(context: Context, uri: Uri, source: File) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
            source.inputStream().use { it.copyTo(output) }
        } ?: error("Could not replace the history document")
        check(LogExport.documentMatches(context, uri, source)) {
            "The history document did not match the prepared file"
        }
    }

    private fun recoveryFailure(context: Context, uri: Uri, original: File, failure: Exception): Nothing {
        Log.e("LogExport", "Original history retained at $original for $uri", failure)
        throw LogExportRecoveryException(
            context.getString(R.string.log_export_recovery_required, original.name),
            failure,
        )
    }
}
