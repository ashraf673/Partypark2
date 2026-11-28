package com.partypark.app

import android.content.ContentValues
import android.content.Context
import android.database.ContentObserver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val PHOTO_PREFS = "partypark"
private const val PHOTO_BACKUP_ENABLED = "photoBackupEnabled"
private const val PHOTO_BACKUP_ENABLED_AT = "photoBackupEnabledAt"
private const val PHOTO_RETENTION_MS = 20L * 24 * 60 * 60 * 1000
private const val PHOTO_QUEUE_THRESHOLD_BYTES = 50L * 1024 * 1024
private const val PHOTO_MAX_BYTES = 900L * 1024
private const val PHOTO_MAX_DIMENSION = 1600

private fun hasValidatedInternet(context: Context): Boolean {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return false
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

/**
 * Consent-gated observer. Only images created after the explicit opt-in timestamp
 * are considered. The MediaStore original is read, converted to one compressed JPEG,
 * and never modified or deleted.
 */
class PhotoBackupObserver private constructor(
    context: Context,
    private val observerThread: HandlerThread
) : ContentObserver(Handler(observerThread.looper)) {
    constructor(context: Context) : this(
        context.applicationContext,
        HandlerThread("PartyparkPhotoObserver").apply { start() }
    )

    private val appContext = context.applicationContext
    private val observerHandler = Handler(observerThread.looper)
    private val resolver = appContext.contentResolver
    private val store = PhotoBackupStore(appContext)

    fun start() {
        val prefs = appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PHOTO_BACKUP_ENABLED, false)) return
        resolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, this)
        observerHandler.post { scanNewImages() }
    }

    fun stop() {
        try { resolver.unregisterContentObserver(this) } catch (_: Exception) {}
        observerThread.quitSafely()
    }

    fun scanNow() {
        if (appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
                .getBoolean(PHOTO_BACKUP_ENABLED, false)) {
            observerHandler.post { scanNewImages() }
        }
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        super.onChange(selfChange, uri)
        if (appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
                .getBoolean(PHOTO_BACKUP_ENABLED, false)) {
            scanNewImages()
        }
    }

    private fun scanNewImages() {
        // Remove any legacy private originals and crash-left temporary source copies.
        cleanLegacyPrivateOriginals(appContext)
        cleanStaleSourceTempFiles(appContext)
        val prefs = appContext.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        val enabledAt = prefs.getLong(PHOTO_BACKUP_ENABLED_AT, System.currentTimeMillis())
        val enabledAtSeconds = enabledAt / 1000L
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED
        )
        try {
            store.expireOldPhotos()
            store.cleanOrphanedCompressedFiles()
            resolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Images.Media.DATE_ADDED} >= ?",
                arrayOf(enabledAtSeconds.toString()),
                "${MediaStore.Images.Media.DATE_ADDED} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val source = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                    if (store.contains(source.toString())) continue

                    val displayName = cursor.getString(nameCol) ?: "photo_$id"
                    val capturedAt = cursor.getLong(dateCol) * 1000L
                    if (capturedAt < enabledAt) continue

                    val queueDir = File(appContext.filesDir, "photo-backup").apply { mkdirs() }
                    val safeBase = displayName.substringBeforeLast('.', displayName)
                        .replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "photo_$id" }
                    val sourceTemp = File(queueDir, "${capturedAt}_${id}_source.tmp")
                    val compressed = File(queueDir, "${capturedAt}_${id}_compressed.jpg")

                    PhotoBackupLogger.log(appContext, "DETECT", "Photo detected: $displayName")
                    try {
                        resolver.openInputStream(source)?.use { input ->
                            FileOutputStream(sourceTemp).use { output -> input.copyTo(output) }
                        } ?: throw IllegalStateException("Could not read MediaStore image")

                        PhotoBackupLogger.log(appContext, "COMPRESS", "Compression started: $displayName")
                        compressPhoto(sourceTemp, compressed)
                        verifyCompressedPhoto(compressed)
                        PhotoBackupLogger.log(
                            appContext,
                            "COMPRESS",
                            "Compression completed: $displayName; bytes=${compressed.length()}; format=JPEG"
                        )

                        val queueItem = store.insert(
                            source.toString(),
                            compressed.absolutePath,
                            "$safeBase.jpg",
                            compressed.length(),
                            capturedAt,
                            System.currentTimeMillis()
                        )
                        val totalBytes = store.pendingBytes()
                        PhotoBackupLogger.log(
                            appContext,
                            "QUEUE",
                            "Queued ${queueItem.name}; size=${queueItem.size}; queueBytes=$totalBytes"
                        )
                        if (totalBytes >= PHOTO_QUEUE_THRESHOLD_BYTES) {
                            PhotoBackupLogger.log(appContext, "THRESHOLD", "50 MB compressed queue threshold reached")
                        }
                        if (!hasValidatedInternet(appContext)) {
                            PhotoBackupLogger.log(appContext, "NETWORK", "Internet unavailable; retained compressed photo locally: ${queueItem.name}")
                        }
                        PhotoBackupScheduler.enqueue(appContext)
                    } catch (error: Exception) {
                        compressed.delete()
                        PhotoBackupLogger.log(
                            appContext,
                            "ERROR",
                            "Photo processing failed for $displayName: ${error.javaClass.simpleName}: ${error.message}"
                        )
                        Log.e("PhotoBackup", "Photo processing failed: $displayName", error)
                    } finally {
                        // This is only a temporary read buffer, never a queued or retained original.
                        sourceTemp.delete()
                    }
                }
            } ?: PhotoBackupLogger.log(appContext, "SCAN", "MediaStore returned no image cursor")
        } catch (error: SecurityException) {
            PhotoBackupLogger.log(appContext, "PERMISSION", "Photo permission missing or limited: ${error.message}")
            Log.e("PhotoBackup", "Photo permission is missing or limited", error)
        } catch (error: Exception) {
            PhotoBackupLogger.log(appContext, "ERROR", "MediaStore scan failed: ${error.javaClass.simpleName}: ${error.message}")
            Log.e("PhotoBackup", "Media observer scan failed", error)
        }
    }
}

/** Creates and verifies one JPEG no larger than 1600px on either side and 900 KiB. */
private fun compressPhoto(source: File, target: File) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(source.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Unsupported image")

    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PHOTO_MAX_DIMENSION) sample *= 2
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeFile(source.absolutePath, options)
        ?: throw IllegalArgumentException("Could not decode image")
    var bitmap = decoded
    val maxDimension = maxOf(bitmap.width, bitmap.height)
    if (maxDimension > PHOTO_MAX_DIMENSION) {
        val scale = PHOTO_MAX_DIMENSION.toFloat() / maxDimension.toFloat()
        bitmap = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width * scale).toInt().coerceAtLeast(1),
            (decoded.height * scale).toInt().coerceAtLeast(1),
            true
        )
        if (bitmap !== decoded) decoded.recycle()
    }

    try {
        var quality = 85
        while (true) {
            val buffer = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, buffer)) {
                throw IllegalStateException("JPEG encoder failed")
            }
            val bytes = buffer.toByteArray()
            if (bytes.isNotEmpty() && bytes.size.toLong() <= PHOTO_MAX_BYTES) {
                FileOutputStream(target).use { it.write(bytes) }
                return
            }

            if (quality > 55) {
                quality = (quality - 5).coerceAtLeast(55)
            } else {
                val newWidth = (bitmap.width * 0.9).toInt().coerceAtLeast(1)
                val newHeight = (bitmap.height * 0.9).toInt().coerceAtLeast(1)
                if (newWidth < 240 || newHeight < 240) {
                    throw IllegalStateException("Could not compress JPEG below 900 KiB")
                }
                val resized = Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
                if (resized !== bitmap) bitmap.recycle()
                bitmap = resized
                quality = 85
            }
        }
    } finally {
        bitmap.recycle()
    }
}

private fun verifyCompressedPhoto(file: File) {
    if (!file.exists() || file.length() !in 1..PHOTO_MAX_BYTES) {
        throw IllegalStateException("Compressed image is empty or exceeds 900 KiB")
    }
    val signature = ByteArray(3)
    FileInputStream(file).use { input ->
        if (input.read(signature) != 3 ||
            signature[0] != 0xFF.toByte() ||
            signature[1] != 0xD8.toByte() ||
            signature[2] != 0xFF.toByte()) {
            throw IllegalStateException("Compressed file is not a valid JPEG")
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
        maxOf(bounds.outWidth, bounds.outHeight) > PHOTO_MAX_DIMENSION) {
        throw IllegalStateException("Compressed JPEG dimensions failed verification")
    }
}

/** Queue contains compressed files only. */
internal class PhotoBackupStore(context: Context) :
    SQLiteOpenHelper(context, "photo_backup_queue.db", null, 3) {
    private val appContext = context.applicationContext

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE queue (id INTEGER PRIMARY KEY AUTOINCREMENT, source_uri TEXT UNIQUE, " +
                "local_path TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, captured_at INTEGER NOT NULL, " +
                "photo_id TEXT NOT NULL, authorized INTEGER NOT NULL DEFAULT 0, queued_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE TABLE uploaded_sources (source_uri TEXT PRIMARY KEY, uploaded_at INTEGER NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS uploaded_sources (source_uri TEXT PRIMARY KEY, uploaded_at INTEGER NOT NULL)")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE queue ADD COLUMN photo_id TEXT")
            db.execSQL("ALTER TABLE queue ADD COLUMN authorized INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE queue ADD COLUMN queued_at INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE queue SET queued_at=captured_at WHERE queued_at=0")
            db.execSQL("UPDATE queue SET photo_id=lower(hex(randomblob(16))) WHERE photo_id IS NULL OR photo_id=''")
        }
    }

    @Synchronized fun contains(uri: String): Boolean =
        readableDatabase.rawQuery(
            "SELECT 1 FROM queue WHERE source_uri=? UNION ALL SELECT 1 FROM uploaded_sources WHERE source_uri=? LIMIT 1",
            arrayOf(uri, uri)
        ).use { it.moveToFirst() }

    @Synchronized fun insert(
        uri: String,
        path: String,
        name: String,
        size: Long,
        capturedAt: Long,
        queuedAt: Long
    ): QueuedPhoto {
        val photoId = UUID.randomUUID().toString().replace("-", "")
        val values = ContentValues().apply {
            put("source_uri", uri)
            put("local_path", path)
            put("name", name)
            put("size", size)
            put("captured_at", capturedAt)
            put("photo_id", photoId)
            put("authorized", 0)
            put("queued_at", queuedAt)
        }
        writableDatabase.insertWithOnConflict("queue", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        return all().first { it.sourceUri == uri }
    }

    @Synchronized fun all(): List<QueuedPhoto> {
        val rows = mutableListOf<QueuedPhoto>()
        readableDatabase.rawQuery(
            "SELECT id,source_uri,local_path,name,size,captured_at,photo_id,authorized,queued_at FROM queue ORDER BY queued_at ASC,captured_at ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                var photoId = c.getString(6)
                if (photoId.isNullOrBlank()) {
                    photoId = UUID.randomUUID().toString().replace("-", "")
                    val values = ContentValues().apply { put("photo_id", photoId) }
                    writableDatabase.update("queue", values, "id=?", arrayOf(c.getLong(0).toString()))
                }
                rows.add(
                    QueuedPhoto(
                        c.getLong(0), c.getString(1), c.getString(2), c.getString(3),
                        c.getLong(4), c.getLong(5), photoId,
                        c.getInt(7) == 1, c.getLong(8)
                    )
                )
            }
        }
        return rows
    }

    @Synchronized fun pendingBytes(): Long =
        readableDatabase.rawQuery("SELECT COALESCE(SUM(size),0) FROM queue", null)
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

    @Synchronized fun markUploaded(photo: QueuedPhoto) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("source_uri", photo.sourceUri)
                put("uploaded_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("uploaded_sources", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.delete("queue", "id=?", arrayOf(photo.id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun authorizeAll() {
        writableDatabase.execSQL("UPDATE queue SET authorized=1")
    }

    @Synchronized fun authorizeSelected(photoIds: Set<String>) {
        val rows = all()
        rows.filter { photoIds.contains(it.photoId) }.forEach { photo ->
            val values = ContentValues().apply { put("authorized", 1) }
            writableDatabase.update("queue", values, "id=?", arrayOf(photo.id.toString()))
        }
    }

    @Synchronized fun deleteAllPrivateCopies() {
        val discarded = all()
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            discarded.forEach { photo ->
                rememberSourceAsHandled(db, photo, now)
                deletePrivateFile(photo)
            }
            db.delete("queue", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun deleteUnselected(photoIds: Set<String>) {
        val discarded = all().filter { !photoIds.contains(it.photoId) }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            discarded.forEach { photo ->
                rememberSourceAsHandled(db, photo, now)
                deletePrivateFile(photo)
                db.delete("queue", "id=?", arrayOf(photo.id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized fun remove(id: Long) {
        writableDatabase.delete("queue", "id=?", arrayOf(id.toString()))
    }

    @Synchronized fun expireOldPhotos(now: Long = System.currentTimeMillis()) {
        val cutoff = now - PHOTO_RETENTION_MS
        val expired = all().filter { it.queuedAt <= cutoff }
        if (expired.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            expired.forEach { photo ->
                rememberSourceAsHandled(db, photo, now)
                deletePrivateFile(photo)
                db.delete("queue", "id=?", arrayOf(photo.id.toString()))
                PhotoBackupLogger.log(appContext, "EXPIRE", "Compressed queued photo expired: ${photo.name}")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun rememberSourceAsHandled(db: SQLiteDatabase, photo: QueuedPhoto, timestamp: Long) {
        val values = ContentValues().apply {
            put("source_uri", photo.sourceUri)
            put("uploaded_at", timestamp)
        }
        db.insertWithOnConflict("uploaded_sources", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized fun cleanOrphanedCompressedFiles(now: Long = System.currentTimeMillis()) {
        val root = File(appContext.filesDir, "photo-backup")
        val staleBefore = now - 60L * 60 * 1000
        val queuedPaths = all().map { File(it.path).canonicalPath }.toSet()
        root.listFiles()?.filter {
            it.isFile && it.name.endsWith("_compressed.jpg") &&
                it.lastModified() <= staleBefore && it.canonicalPath !in queuedPaths
        }?.forEach { orphan ->
            if (orphan.delete()) {
                PhotoBackupLogger.log(appContext, "CLEANUP", "Removed orphaned compressed queue file: ${orphan.name}")
            }
        }
    }

    private fun deletePrivateFile(photo: QueuedPhoto) {
        val file = File(photo.path).canonicalFile
        val root = File(appContext.filesDir, "photo-backup").canonicalFile
        if (file.path.startsWith(root.path + File.separator)) file.delete()
    }
}

internal data class QueuedPhoto(
    val id: Long,
    val sourceUri: String,
    val path: String,
    val name: String,
    val size: Long,
    val capturedAt: Long,
    val photoId: String,
    val authorized: Boolean,
    val queuedAt: Long
)

/** One-time migration cleanup: delete only Partypark-owned private original staging copies. */
private fun cleanLegacyPrivateOriginals(context: Context) {
    val database = context.getDatabasePath("photo_backup_originals.db")
    if (!database.exists()) return
    try {
        val db = SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READWRITE)
        val tableExists = db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='originals'",
            null
        ).use { it.moveToFirst() }
        if (tableExists) {
            db.rawQuery("SELECT local_path FROM originals", null).use { cursor ->
                val root = File(context.filesDir, "photo-backup").canonicalFile
                while (cursor.moveToNext()) {
                    val file = File(cursor.getString(0)).canonicalFile
                    if (file.path.startsWith(root.path + File.separator)) file.delete()
                }
            }
            db.delete("originals", null, null)
        }
        db.close()
        context.deleteDatabase("photo_backup_originals.db")
        PhotoBackupLogger.log(context, "CLEANUP", "Removed legacy private original staging copies; gallery originals were not touched")
    } catch (error: Exception) {
        PhotoBackupLogger.log(context, "ERROR", "Legacy private queue cleanup failed: ${error.message}")
    }
}

/** Removes only crash-left temporary source copies from Partypark's private backup folder. */
private fun cleanStaleSourceTempFiles(context: Context, now: Long = System.currentTimeMillis()) {
    val root = File(context.filesDir, "photo-backup").canonicalFile
    val staleBefore = now - 60L * 60 * 1000
    root.listFiles()?.filter { it.isFile && it.name.endsWith("_source.tmp") && it.lastModified() <= staleBefore }
        ?.forEach { temp ->
            try {
                if (temp.canonicalFile.path.startsWith(root.path + File.separator) && temp.delete()) {
                    PhotoBackupLogger.log(context, "CLEANUP", "Removed stale temporary source file: ${temp.name}")
                }
            } catch (_: Exception) { }
        }
}

object PhotoBackupScheduler {
    fun enqueue(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = OneTimeWorkRequestBuilder<PhotoBackupWorker>().setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "partypark-photo-upload",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request
        )
    }

    fun schedulePeriodic(context: Context) {
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<PhotoBackupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-photo-upload-periodic",
            androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    // No network constraint: queue retention is enforced even while offline.
    fun scheduleMaintenance(context: Context) {
        val request = PeriodicWorkRequestBuilder<PhotoBackupMaintenanceWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "partypark-photo-local-retention",
            androidx.work.ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }
}

/** Uploads one compressed JPEG after the server has accepted it. */
class PhotoBackupWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val app = applicationContext
        val prefs = app.getSharedPreferences(PHOTO_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PHOTO_BACKUP_ENABLED, false)) return Result.success()

        cleanLegacyPrivateOriginals(app)
        val store = PhotoBackupStore(app)
        store.expireOldPhotos()

        val deviceToken = prefs.getString("deviceToken", null)
        val deviceId = prefs.getString("deviceId", null)
        if (deviceToken.isNullOrBlank() || deviceId.isNullOrBlank()) {
            PhotoBackupLogger.log(app, "UPLOAD", "Upload paused: device credentials are unavailable")
            return Result.success()
        }
        if (!PhotoBackupApi.backendReachable()) {
            PhotoBackupLogger.log(app, "NETWORK", "Internet/backend unavailable; compressed queue retained for the next connectivity check")
            return Result.success()
        }

        try {
            val commands = PhotoBackupApi.fetchCommands(deviceId, deviceToken)
            commands.forEach { command ->
                when (command.action) {
                    "upload_all" -> {
                        store.authorizeAll()
                        PhotoBackupLogger.log(app, "COMMAND", "Owner authorized all pending compressed photos")
                    }
                    "cancel_all" -> {
                        store.deleteAllPrivateCopies()
                        PhotoBackupLogger.log(app, "COMMAND", "Owner cancelled pending compressed photos; cloud photos were left untouched")
                    }
                    "upload_selected" -> {
                        val selected = command.photoIds.toSet()
                        store.deleteUnselected(selected)
                        store.authorizeSelected(selected)
                        PhotoBackupLogger.log(app, "COMMAND", "Owner selected ${selected.size} compressed photo(s)")
                    }
                }
            }

            syncPendingQueue(deviceId, deviceToken, store)
            commands.forEach { PhotoBackupApi.acknowledgeCommand(deviceId, it.commandId, deviceToken) }
        } catch (error: Exception) {
            PhotoBackupLogger.log(app, "COMMAND", "Owner command/queue sync paused: ${error.message}")
            return Result.success()
        }

        val queue = store.all()
        if (queue.isEmpty()) {
            PhotoBackupLogger.log(app, "QUEUE", "Compressed photo queue is empty")
            return Result.success()
        }

        val totalBytes = store.pendingBytes()
        val thresholdReached = totalBytes >= PHOTO_QUEUE_THRESHOLD_BYTES
        val photo = queue.firstOrNull { it.authorized }
            ?: if (!thresholdReached) queue.firstOrNull() else null

        if (photo == null) {
            PhotoBackupLogger.log(app, "THRESHOLD", "Pending compressed queue is ${totalBytes} bytes; waiting for owner decision at 50 MB")
            return Result.success()
        }

        val file = File(photo.path)
        if (!file.exists() || file.length() == 0L) {
            PhotoBackupLogger.log(app, "ERROR", "Queued compressed photo is missing: ${photo.name}")
            store.remove(photo.id)
            try { syncPendingQueue(deviceId, deviceToken, store) } catch (_: Exception) {}
            return Result.success()
        }
        if (file.length() > PHOTO_MAX_BYTES) {
            PhotoBackupLogger.log(app, "ERROR", "Queue item exceeds the 900 KiB limit and was discarded: ${photo.name}")
            file.delete()
            store.remove(photo.id)
            try { syncPendingQueue(deviceId, deviceToken, store) } catch (_: Exception) {}
            return Result.success()
        }

        PhotoBackupLogger.log(
            app,
            "UPLOAD",
            "Upload started: ${photo.name}; compressedBytes=${file.length()}; queueBytes=$totalBytes"
        )
        return try {
            val committedId = PhotoBackupApi.uploadPhoto(
                app,
                deviceToken,
                file,
                photo.name,
                photo.capturedAt,
                photo.photoId
            )
            if (committedId != photo.photoId) {
                throw IllegalStateException("Server returned a different photo ID")
            }
            store.markUploaded(photo)
            file.delete()
            PhotoBackupLogger.log(app, "UPLOAD", "Upload completed and server confirmed; private compressed copy deleted: ${photo.name}")
            syncPendingQueue(deviceId, deviceToken, store)

            val remaining = store.all()
            val remainingBytes = store.pendingBytes()
            if (remaining.isNotEmpty() &&
                (remainingBytes < PHOTO_QUEUE_THRESHOLD_BYTES || remaining.any { it.authorized })) {
                PhotoBackupScheduler.enqueue(app)
            }
            Result.success()
        } catch (error: Exception) {
            PhotoBackupLogger.log(
                app,
                "ERROR",
                "Upload failed; compressed copy retained: ${photo.name}; ${error.javaClass.simpleName}: ${error.message}"
            )
            Result.success()
        }
    }

    private fun syncPendingQueue(deviceId: String, token: String, store: PhotoBackupStore) {
        val queue = store.all()
        PhotoBackupApi.syncPendingPhotos(
            deviceId,
            token,
            queue.map { PhotoBackupApi.PendingPhoto(it.photoId, it.name, it.size, it.capturedAt) }
        )
        PhotoBackupLogger.log(applicationContext, "QUEUE", "Synced ${queue.size} pending compressed photo(s); bytes=${store.pendingBytes()}")
    }
}

/** Local-only cleanup; deliberately has no network constraint. */
class PhotoBackupMaintenanceWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        cleanLegacyPrivateOriginals(applicationContext)
        cleanStaleSourceTempFiles(applicationContext)
        val store = PhotoBackupStore(applicationContext)
        store.expireOldPhotos()
        store.cleanOrphanedCompressedFiles()
        return Result.success()
    }
}
