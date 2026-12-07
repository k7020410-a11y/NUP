package com.nupmanager

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

const val EXTRACTION_WORK_NAME = "nup-full-extraction"
private const val EXTRACTION_CHANNEL_ID = "nup_extraction"
private const val EXTRACTION_NOTIFICATION_ID = 7401

/** Durable record used to restore the picker selections and offer an explicit retry. */
data class ExtractionJobRecord(
    val id: String,
    val sourceUri: String,
    val destinationUri: String,
    val outputFolderName: String
)

object ExtractionJobStore {
    private const val PREFS = "nup_extraction_job"
    private const val KEY_ID = "id"
    private const val KEY_SOURCE = "source"
    private const val KEY_DESTINATION = "destination"
    private const val KEY_FOLDER = "folder"

    fun load(context: Context): ExtractionJobRecord? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = prefs.getString(KEY_ID, null) ?: return null
        val source = prefs.getString(KEY_SOURCE, null) ?: return null
        val destination = prefs.getString(KEY_DESTINATION, null) ?: return null
        val folder = prefs.getString(KEY_FOLDER, null) ?: return null
        return ExtractionJobRecord(id, source, destination, folder)
    }

    fun newJob(context: Context, source: Uri, destination: Uri, sourceName: String): ExtractionJobRecord {
        val id = UUID.randomUUID().toString()
        val base = sourceName.substringBeforeLast('.', sourceName).ifBlank { "package" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_").take(48).ifBlank { "package" }
        val record = ExtractionJobRecord(id, source.toString(), destination.toString(), "${base}_extracted_${id.take(8)}")
        save(context, record)
        context.filesDir.resolve("nup-extraction-$id.log").delete()
        context.filesDir.resolve("nup-extraction-$id.checkpoint").delete()
        return record
    }

    private fun save(context: Context, record: ExtractionJobRecord) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ID, record.id)
            .putString(KEY_SOURCE, record.sourceUri)
            .putString(KEY_DESTINATION, record.destinationUri)
            .putString(KEY_FOLDER, record.outputFolderName)
            .commit()
    }

    fun enqueue(context: Context, record: ExtractionJobRecord, replace: Boolean = false) {
        val input = Data.Builder()
            .putString(NupExtractionWorker.KEY_JOB_ID, record.id)
            .putString(NupExtractionWorker.KEY_SOURCE_URI, record.sourceUri)
            .putString(NupExtractionWorker.KEY_DESTINATION_URI, record.destinationUri)
            .putString(NupExtractionWorker.KEY_OUTPUT_FOLDER, record.outputFolderName)
            .build()
        val request = OneTimeWorkRequestBuilder<NupExtractionWorker>()
            .setInputData(input)
            .addTag("nup-extraction-${record.id}")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            EXTRACTION_WORK_NAME,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun logFile(context: Context, jobId: String): File = context.filesDir.resolve("nup-extraction-$jobId.log")
}

class NupExtractionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_SOURCE_URI = "source_uri"
        const val KEY_DESTINATION_URI = "destination_uri"
        const val KEY_OUTPUT_FOLDER = "output_folder"
    }

    private val manager by lazy { applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val sourceUri = inputData.getString(KEY_SOURCE_URI)?.let(Uri::parse) ?: return Result.failure()
        val destinationUri = inputData.getString(KEY_DESTINATION_URI)?.let(Uri::parse) ?: return Result.failure()
        val outputFolder = inputData.getString(KEY_OUTPUT_FOLDER) ?: return Result.failure()
        val log = ExtractionJobStore.logFile(applicationContext, jobId)
        val journal = FileCheckpoint(applicationContext.filesDir.resolve("nup-extraction-$jobId.checkpoint"))
        var publicLog: DocumentFile? = null
        val pendingPublicLog = StringBuilder()
        var lastNotificationAt = 0L
        var lastPublicFlushAt = 0L

        return try {
            ensureNotificationChannel()
            setForeground(foregroundInfo("Preparing extraction", 0, 0))
            appendLog(log, "${if (journal.completed.isEmpty()) "START" else "RESUME"} output=$outputFolder source=$sourceUri")
            val result = NupExtractor(applicationContext).extract(
                sourceUri = sourceUri,
                destinationTreeUri = destinationUri,
                outputFolderName = outputFolder,
                completedFileIndices = journal.completed,
                onOutputRoot = { _ ->
                    val destination = DocumentFile.fromTreeUri(applicationContext, destinationUri)
                    val publicLogName = "NUP-extraction-${jobId.take(8)}.log"
                    publicLog = destination?.findFile(publicLogName) ?: destination?.createFile("text/plain", publicLogName)
                    if (publicLog == null) appendLog(log, "PUBLIC_LOG_WARNING destination log file unavailable")
                    pendingPublicLog.append("${timestamp()} ${if (journal.completed.isEmpty()) "Started" else "Resumed"} extraction; output folder: $outputFolder\n")
                },
                onFileCompleted = { index, path ->
                    if (journal.mark(index)) {
                        appendLog(log, "DONE index=$index path=${safeLogText(path)}")
                        pendingPublicLog.append("${timestamp()} DONE [$index] ${safeLogText(path)}\n")
                    }
                },
                onProgress = { current, total, name ->
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (current == total || now - lastNotificationAt >= 1000L) {
                        lastNotificationAt = now
                        val shortName = name.takeLast(100)
                        runBlocking {
                            setProgress(workDataOf("current" to current, "total" to total, "file" to shortName))
                            setForeground(foregroundInfo("Extracting $current / $total", current, total))
                        }
                    }
                    if (pendingPublicLog.isNotEmpty() &&
                        (current == total || current % 16 == 0 || now - lastPublicFlushAt >= 5000L)) {
                        appendPublicLog(publicLog, pendingPublicLog.toString())
                        pendingPublicLog.clear()
                        lastPublicFlushAt = now
                    }
                }
            )
            appendLog(log, "COMPLETE files=${result.extractedFiles} bytes=${result.extractedBytes} folder=${result.outputFolderName}")
            pendingPublicLog.append("${timestamp()} COMPLETE: ${result.extractedFiles} files, ${result.extractedBytes} bytes\n")
            appendPublicLog(publicLog, pendingPublicLog.toString())
            Result.success(workDataOf("folder" to result.outputFolderName, "files" to result.extractedFiles))
        } catch (error: Throwable) {
            appendLog(log, "FAILED ${error.javaClass.simpleName}: ${safeLogText(error.localizedMessage ?: error.message ?: "Unknown error")}")
            pendingPublicLog.append("${timestamp()} FAILED: ${safeLogText(error.localizedMessage ?: error.message ?: "Unknown error")}\n")
            appendPublicLog(publicLog, pendingPublicLog.toString())
            Result.failure(workDataOf("error" to (error.localizedMessage ?: error.message ?: "Unknown error")))
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(EXTRACTION_CHANNEL_ID, "NUP extraction", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun foregroundInfo(message: String, current: Int, total: Int): ForegroundInfo {
        val progress = if (total > 0) (current * 100 / total).coerceIn(0, 100) else 0
        val notification = NotificationCompat.Builder(applicationContext, EXTRACTION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("NUP Manager — extraction")
            .setContentText(message)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, total <= 0)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(EXTRACTION_NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(EXTRACTION_NOTIFICATION_ID, notification)
        }
    }

    private fun appendLog(file: File, line: String) {
        FileOutputStream(file, true).bufferedWriter().use { writer ->
            writer.append(timestamp()).append(' ').append(line).append('\n')
        }
    }

    private fun appendPublicLog(document: DocumentFile?, text: String) {
        if (document == null || text.isEmpty()) return
        try {
            applicationContext.contentResolver.openOutputStream(document.uri, "wa")?.bufferedWriter()?.use { it.append(text) }
        } catch (error: Throwable) {
            appendLog(ExtractionJobStore.logFile(applicationContext, inputData.getString(KEY_JOB_ID).orEmpty()),
                "PUBLIC_LOG_ERROR ${safeLogText(error.message ?: "write failed")}")
        }
    }

    private fun timestamp(): String = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
    private fun safeLogText(value: String): String = value.replace('\n', ' ').replace('\r', ' ')

    private class FileCheckpoint(private val file: File) {
        val completed: MutableSet<Int> = file.takeIf { it.exists() }?.readLines()
            ?.mapNotNull { it.toIntOrNull() }?.toMutableSet() ?: mutableSetOf()

        fun mark(index: Int): Boolean {
            if (!completed.add(index)) return false
            FileOutputStream(file, true).use { output ->
                output.write("$index\n".toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            return true
        }
    }
}
