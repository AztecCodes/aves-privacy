package deckers.thibault.aves

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.drew.metadata.xmp.XmpDirectory
import deckers.thibault.aves.metadata.Metadata
import deckers.thibault.aves.metadata.metadataextractor.MetadataExtractorHelper
import deckers.thibault.aves.metadata.metadataextractor.SafeXmpReader
import deckers.thibault.aves.metadata.xmp.XMP
import deckers.thibault.aves.metadata.xmp.XMP.hasHdrGainMap
import deckers.thibault.aves.metadata.xmp.XMP.isMotionPhoto
import deckers.thibault.aves.model.ContentAddress
import deckers.thibault.aves.model.EntryFields
import deckers.thibault.aves.model.FieldMap
import deckers.thibault.aves.model.provider.ImageProvider
import deckers.thibault.aves.model.provider.MediaStoreImageProvider
import deckers.thibault.aves.utils.LogUtils
import deckers.thibault.aves.utils.MimeTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Removes metadata from new photos and videos, and gives them random names, while the app is closed.
// Write access comes from the folder granted by the user, as `MANAGE_MEDIA` requires a visible activity.
// This does not use `WorkManager`, because it drops the trigger when the app was swiped away from the recent apps.
class AutoCleanService : JobService() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null
    private val provider = MediaStoreImageProvider()
    private val preferences by lazy { preferences(this) }

    override fun onStartJob(params: JobParameters): Boolean {
        currentJob = ioScope.launch {
            mutex.withLock {
                try {
                    val failureCount = processNewItems()
                    if (failureCount > 0) notifyFailure(failureCount)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "failed to process new items", e)
                }
            }
            ensureActive()
            // wait for the next items, including the ones added during this job
            waitForNewItems(this@AutoCleanService)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        currentJob?.cancel()
        return true
    }

    private suspend fun processNewItems(): Int {
        val removeMetadataDir = preferences.getString(PREF_REMOVE_METADATA_DIR, null)
        val randomizeNamesDir = preferences.getString(PREF_RANDOMIZE_NAMES_DIR, null)
        if (removeMetadataDir == null && randomizeNamesDir == null) return 0

        if (preferences.getString(PREF_MEDIA_STORE_VERSION, null) != MediaStore.getVersion(this)) {
            // IDs are no longer valid, and existing items must never be mistaken for new ones
            resetBaseline(this)
            return 0
        }

        val tracker = NewItemTracker(
            baseId = preferences.getLong(PREF_BASE_ID, Long.MAX_VALUE),
            sinceSecs = preferences.getLong(PREF_SINCE_SECS, Long.MAX_VALUE),
            doneIds = preferences.getStringSet(PREF_DONE_IDS, null)?.map { it.toLong() } ?: listOf(),
        )
        val dirs = listOfNotNull(removeMetadataDir, randomizeNamesDir)
        var failureCount = 0
        do {
            val items = MEDIA_URIS.flatMap { queryNewItems(it, dirs, tracker) }
            for (item in items) {
                currentCoroutineContext().ensureActive()
                val path = item.address.path!!
                var newId: Long? = null
                val cleaned = removeMetadataDir == null || !path.startsWith(removeMetadataDir) || attempt(item) { removeMetadata(item) }
                val renamed = randomizeNamesDir == null || !path.startsWith(randomizeNamesDir) || attempt(item) { newId = randomizeName(item) }
                if (!cleaned || !renamed) failureCount++

                tracker.markDone(item.id)
                newId?.let { tracker.markDone(it) }
                preferences.edit(commit = true) {
                    putLong(PREF_BASE_ID, tracker.baseId)
                    putStringSet(PREF_DONE_IDS, tracker.doneIds.map { it.toString() }.toSet())
                }
            }
        } while (items.isNotEmpty())
        return failureCount
    }

    private suspend fun attempt(item: Item, action: suspend () -> Unit): Boolean {
        try {
            action()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // including `OutOfMemoryError` and `NoClassDefFoundError`
            Log.w(LOG_TAG, "failed to process ${item.address}", e)
            // not a failure if the item was deleted in the meantime
            return !ImageProvider.contentExists(this, item.address.uri)
        }
        return true
    }

    private fun queryNewItems(mediaUri: Uri, dirs: List<String>, tracker: NewItemTracker): List<Item> {
        val items = ArrayList<Item>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val selection = "${MediaStore.MediaColumns._ID} > ?"
        contentResolver.query(mediaUri, projection, selection, arrayOf(tracker.baseId.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val path = cursor.getString(1)
                val mimeType = cursor.getString(2)
                if (path != null && mimeType != null && dirs.any(path::startsWith) && tracker.isNew(id, cursor.getLong(4))) {
                    val uri = ContentUris.withAppendedId(mediaUri, id)
                    items.add(Item(id, ContentAddress(mimeType = mimeType, uri = uri, path = path, pageId = null), cursor.getLong(3)))
                }
            }
        }
        return items
    }

    private suspend fun removeMetadata(item: Item) {
        // keep XMP when the image needs it, as losing the embedded video or HDR cannot be undone
        val types = if (needsXmp(item)) REMOVED_TYPES - Metadata.TYPE_XMP else REMOVED_TYPES
        suspendCancellableCoroutine { cont ->
            provider.removeMetadataTypes(
                context = this,
                contentAddress = item.address,
                sizeBytes = item.sizeBytes,
                c2paActions = listOf(),
                types = types,
                keepDate = true,
                callback = object : ImageProvider.ImageOpCallback {
                    override fun onSuccess(fields: FieldMap) = cont.resume(Unit)
                    override fun onFailure(throwable: Throwable) = cont.resumeWithException(throwable)
                },
            )
        }
    }

    private fun needsXmp(item: Item): Boolean {
        val mimeType = item.address.mimeType
        if (mimeType != MimeTypes.JPEG && !MimeTypes.isIsoBMFFImage(mimeType)) return false

        val options = SafeXmpReader.MAXIMAL_PARSE_OPTIONS
        val xmpMetas = Metadata.openSafeInputStream(this, item.address, item.sizeBytes)?.use { input ->
            MetadataExtractorHelper.safeRead(input, item.sizeBytes, item.address.path, options)
                .getDirectoriesOfType(XmpDirectory::class.java).map { it.xmpMeta }
        } ?: listOf()
        var needed = xmpMetas.any { it.isMotionPhoto() || it.hasHdrGainMap() }
        XMP.checkIsoBMFFImage(this, item.address, xmpMetas.isNotEmpty(), options) {
            needed = it.isMotionPhoto() || it.hasHdrGainMap()
        }
        return needed
    }

    private suspend fun randomizeName(item: Item): Long? {
        val oldPath = item.address.path!!
        val oldFile = File(oldPath)
        val mimeType = item.address.mimeType
        // same format as `RandomNamingProcessor` on Dart side
        val name = ByteArray(8).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val newFields = provider.renameSingle(
            context = this,
            mimeType = mimeType,
            oldMediaUri = item.address.uri,
            oldPath = oldPath,
            newFile = File(oldFile.parentFile, name + MimeTypes.extensionFor(mimeType, oldFile.extension)),
        )
        return (newFields[EntryFields.CONTENT_ID] as Number?)?.toLong()
    }

    // no effect without the notification permission
    @SuppressLint("MissingPermission")
    private fun notifyFailure(count: Int) {
        val context = this
        val title = getString(R.string.auto_clean_channel_name)
        val manager = NotificationManagerCompat.from(context)
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(NOTIFICATION_CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName(title).build()
        )
        val openAppIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val message = getString(R.string.auto_clean_notification_failure, count)
        manager.notify(
            NOTIFICATION_ID, NotificationCompat.Builder(context, NOTIFICATION_CHANNEL)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setSmallIcon(R.drawable.ic_notification)
                .setContentIntent(openAppIntent)
                .setAutoCancel(true)
                .build()
        )
    }

    private class Item(val id: Long, val address: ContentAddress, val sizeBytes: Long)

    companion object {
        private val LOG_TAG = LogUtils.createTag<AutoCleanService>()

        // `WorkManager` uses positive IDs
        private const val JOB_ID = -1
        private const val INITIAL_DELAY_MILLIS = 10_000L
        private const val NOTIFICATION_CHANNEL = "auto_clean"
        private const val NOTIFICATION_ID = 2

        private const val PREF_REMOVE_METADATA_DIR = "remove_metadata_dir"
        private const val PREF_RANDOMIZE_NAMES_DIR = "randomize_names_dir"
        private const val PREF_MEDIA_STORE_VERSION = "media_store_version"
        private const val PREF_BASE_ID = "base_id"
        private const val PREF_SINCE_SECS = "since_secs"
        private const val PREF_DONE_IDS = "done_ids"

        private val MEDIA_URIS = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)

        // without the types affecting how the image looks, e.g. ICC profile
        private val REMOVED_TYPES = setOf(
            Metadata.TYPE_C2PA,
            Metadata.TYPE_COMMENT,
            Metadata.TYPE_EXIF,
            Metadata.TYPE_IPTC,
            Metadata.TYPE_PHOTOSHOP_IRB,
            Metadata.TYPE_XMP,
        )

        private val random = SecureRandom()

        // held while files are modified
        val mutex = Mutex()

        private fun preferences(context: Context) = context.getSharedPreferences("auto_clean", Context.MODE_PRIVATE)

        // called on app start, and when settings change
        suspend fun configure(context: Context, removeMetadataDir: String?, randomizeNamesDir: String?) {
            // stop the running job, and wait for it to finish the current item
            jobScheduler(context).cancel(JOB_ID)
            mutex.withLock {
                val preferences = preferences(context)
                if (removeMetadataDir == null && randomizeNamesDir == null) {
                    preferences.edit(commit = true) { clear() }
                } else {
                    if (!preferences.contains(PREF_BASE_ID)) resetBaseline(context)
                    preferences.edit(commit = true) {
                        putString(PREF_REMOVE_METADATA_DIR, removeMetadataDir)
                        putString(PREF_RANDOMIZE_NAMES_DIR, randomizeNamesDir)
                    }
                    start(context)
                }
            }
        }

        // catch up with what was missed, but give other apps time to finish writing
        fun start(context: Context) {
            if (preferences(context).contains(PREF_BASE_ID)) {
                schedule(context) { setMinimumLatency(INITIAL_DELAY_MILLIS) }
            }
        }

        private fun waitForNewItems(context: Context) = schedule(context) {
            MEDIA_URIS.forEach { addTriggerContentUri(JobInfo.TriggerContentUri(it, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)) }
        }

        private fun schedule(context: Context, addConstraints: JobInfo.Builder.() -> Unit) {
            val component = ComponentName(context, AutoCleanService::class.java)
            jobScheduler(context).schedule(JobInfo.Builder(JOB_ID, component).apply(addConstraints).build())
        }

        private fun jobScheduler(context: Context) = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler

        private fun resetBaseline(context: Context) {
            val maxId = MEDIA_URIS.maxOf { uri ->
                val projection = arrayOf(MediaStore.MediaColumns._ID)
                val cursor = context.contentResolver.query(uri, projection, null, null, "${MediaStore.MediaColumns._ID} DESC")
                    ?: throw IllegalStateException("failed to query uri=$uri")
                cursor.use { if (it.moveToFirst()) it.getLong(0) else 0L }
            }
            preferences(context).edit(commit = true) {
                putString(PREF_MEDIA_STORE_VERSION, MediaStore.getVersion(context))
                putLong(PREF_BASE_ID, maxId)
                putLong(PREF_SINCE_SECS, System.currentTimeMillis() / 1000)
                remove(PREF_DONE_IDS)
            }
        }
    }
}

// jobs waiting for new items do not survive a reboot
class AutoCleanStartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AutoCleanService.start(context)
}

// Tells new items apart from the ones which existed before, and the ones already processed.
// Comparing with the last processed ID is not enough, as items may be published in a different order,
// e.g. a video is only visible at the end of the recording.
class NewItemTracker(baseId: Long, private val sinceSecs: Long, doneIds: Collection<Long>) {
    var baseId = baseId
        private set

    private val _doneIds = doneIds.toSortedSet()
    val doneIds: Set<Long> = _doneIds

    // the modification date protects old files getting a new ID, e.g. when mounting an SD card
    fun isNew(id: Long, dateModifiedSecs: Long) = id > baseId && dateModifiedSecs >= sinceSecs && !_doneIds.contains(id)

    fun markDone(id: Long) {
        _doneIds.add(id)
        // shortcut: an item published after 1000 newer ones is skipped, raise the limit if that ever happens
        while (_doneIds.size > MAX_DONE_IDS) {
            baseId = _doneIds.first()
            _doneIds.remove(baseId)
        }
    }

    companion object {
        const val MAX_DONE_IDS = 1000
    }
}
