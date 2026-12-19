package io.openwaters.slackwater.android.data

import io.openwaters.slackwater.android.calendars.CalendarStateStore
import android.content.Context
import io.openwaters.slackwater.android.widgets.WidgetRefreshWorker
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.openwaters.slackwater.android.core.station.StationId
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/** One file per station and kind. A station's tide preview and its full tide model can coexist. */
enum class ModelKind(internal val suffix: String) {
    TIDE("tide"),
    TIDE_PREVIEW("tide-preview"),
    CURRENT("current"),
    ONLINE_WINDOW("online"),
}

sealed interface StoredModel {
    data object Missing : StoredModel

    /** [record] is the whole stored object, including fields this build does not know, so a rewrite keeps them. */
    class Ready internal constructor(val version: Int, private val text: String) : StoredModel {
        val record: JSONObject get() = JSONObject(text)
    }

    /** The file stays on disk: a newer build can still read an unsupported version, and a write replaces it. */
    data class Unavailable(val reason: Reason) : StoredModel {
        enum class Reason { CORRUPT, UNREADABLE, UNSUPPORTED_VERSION, WRONG_STATION }
    }
}

/**
 * Models and windows fitted or fetched on this device, as versioned JSON records written by atomic replacement,
 * so a reader such as a widget sees the old record or the new one and never a partial file.
 *
 * Every record carries [VERSION_FIELD] and [STATION_FIELD]. This build reads versions up to [SCHEMA_VERSION].
 * The files live in the no-backup directory, so they are excluded from cloud backup and device transfer.
 *
 * Records keep fields this build does not know, so a field that describes the fit or its data (a window, a recipe
 * stamp) needs a new [SCHEMA_VERSION]: an older build rewriting the record would otherwise keep a stale value.
 *
 * The optional IWLS handle is safe on schema 2 because every tide refit constructs a fresh record,
 * including on downgrade. A missing handle disables live widget readings. Never patch tide fits in place.
 *
 * A legacy file can serve its canonical CHS key when the catalog records the exact identity migration.
 * Use one store per directory, in one process: [get] is that store, and its writes are serialized in memory.
 * An [IOException] after the rename (a failed directory sync) means the new record is in place but may not survive
 * a power loss.
 */
class ModelStore internal constructor(
    private val directory: File,
    private val currentTier: (StationId) -> ModelKind? = { null },
    legacyIds: () -> Map<StationId, StationId> = { emptyMap() },
    private val invalidate: suspend (StationId, ModelKind) -> Unit = { _, _ -> },
) {
    private val legacyByCanonical by lazy(legacyIds)
    private val canonicalByLegacy by lazy { legacyByCanonical.entries.associate { (id, legacy) -> legacy to id } }

    private suspend fun invalidateFit(id: StationId, kind: ModelKind) {
        if (kind == ModelKind.TIDE || kind == ModelKind.CURRENT) invalidate(id, kind)
    }

    private var sweptTemporaries = false
    private val _revision = MutableStateFlow(0L)
    private val stationRevisions = ConcurrentHashMap<StationId, Long>()

    /** Increases after every replacement or removal that reached disk, for views that show whether a model is stored. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    internal fun revisionFor(id: StationId) = revision.map { stationRevisions[id] ?: 0L }.distinctUntilChanged()

    private fun publishRevision(id: StationId) {
        stationRevisions.merge(id, 1L, Long::plus)
        _revision.update { it + 1 }
    }

    suspend fun read(id: StationId, kind: ModelKind): StoredModel = withContext(Dispatchers.IO) { readFile(id, kind) }

    private fun permitted(id: StationId, kind: ModelKind): Boolean =
        kind !in currentKinds || (currentTier(id) ?: kind) == kind

    private fun readFile(id: StationId, kind: ModelKind): StoredModel {
        if (!permitted(id, kind)) return StoredModel.Missing
        val current = readStoredFile(id, kind)
        if (current != StoredModel.Missing) return current
        val legacy = legacyByCanonical[id] ?: return current
        return when (val stored = readStoredFile(legacy, kind)) {
            is StoredModel.Ready -> StoredModel.Ready(stored.version, stored.record.put(STATION_FIELD, id.value).toString())
            else -> stored
        }
    }

    private fun readStoredFile(id: StationId, kind: ModelKind): StoredModel {
        val file = fileFor(id, kind)
        val bytes = try {
            file.readBytes()
        } catch (_: FileNotFoundException) {
            // Also thrown for a file that exists but cannot be opened, which must not read as never fitted.
            return if (file.exists()) StoredModel.Unavailable(StoredModel.Unavailable.Reason.UNREADABLE) else StoredModel.Missing
        }
        return decode(bytes, id)
    }

    /**
     * Replaces the station's record of [kind]. The record's own [VERSION_FIELD], when present, must be one this
     * build writes, so a record read from a newer build is never restamped as an older one.
     */
    suspend fun write(id: StationId, kind: ModelKind, record: JSONObject) {
        val bytes = encode(id, kind, record)
        withContext(Dispatchers.IO) {
            alertInputLock.withLock {
                writeLocked(id, kind, bytes)
            }
        }
    }

    /**
     * Reads, changes and writes the station's record of [kind] with no other write in between, for records that
     * merge new data into old, such as online windows. Returning null leaves the stored file as it is.
     */
    suspend fun update(id: StationId, kind: ModelKind, change: (StoredModel) -> JSONObject?) {
        withContext(Dispatchers.IO) {
            alertInputLock.withLock {
                val next = change(readFile(id, kind)) ?: return@withLock
                val bytes = encode(id, kind, next)
                writeLocked(id, kind, bytes)
            }
        }
    }

    private suspend fun writeLocked(id: StationId, kind: ModelKind, bytes: ByteArray) {
        require(permitted(id, kind)) { "Catalog does not permit $kind for ${id.value}" }
        prepare()
        invalidateFit(id, kind)
        replace(id, fileFor(id, kind), bytes)
        if (kind in currentKinds) {
            for (other in currentKinds) {
                if (!permitted(id, other)) removeObsolete(id, other)
            }
        }
    }

    internal suspend fun reconcileCurrentTiers() = withContext(Dispatchers.IO) {
        alertInputLock.withLock {
            for (kind in currentKinds) {
                for (id in idsOnDisk(kind)) {
                    if (!permitted(id, kind)) removeObsolete(id, kind)
                }
            }
        }
    }

    private suspend fun removeObsolete(id: StationId, kind: ModelKind) {
        if (fileFor(id, kind).isFile) {
            invalidate(id, kind)
            delete(id, kind)
        }
    }

    private fun encode(id: StationId, kind: ModelKind, record: JSONObject): ByteArray {
        val stamped = JSONObject(record.toString() ?: throw IllegalArgumentException("Model holds a non-finite number"))
        if (stamped.has(VERSION_FIELD) && (stamped.opt(VERSION_FIELD) as? Int)?.let { it in 1..SCHEMA_VERSION } != true) {
            throw IllegalArgumentException("Cannot write a model of version ${stamped.opt(VERSION_FIELD)}")
        }
        if (stamped.has(STATION_FIELD) && stamped.optString(STATION_FIELD) != id.value) {
            throw IllegalArgumentException("Model for ${stamped.opt(STATION_FIELD)} written as ${id.value}")
        }
        if (kind == ModelKind.TIDE && stamped.opt(VERSION_FIELD) == 1) stamped.rotateLegacyM3()
        stamped.put(VERSION_FIELD, SCHEMA_VERSION).put(STATION_FIELD, id.value)
        return stamped.toString().toByteArray(Charsets.UTF_8)
    }

    suspend fun remove(id: StationId, kind: ModelKind) {
        withContext(Dispatchers.IO) {
            alertInputLock.withLock {
                if (permitted(id, kind)) {
                    invalidateFit(id, kind)
                    legacyByCanonical[id]?.let { delete(it, kind, notifyAs = id) }
                    delete(id, kind)
                } else {
                    removeObsolete(id, kind)
                }
            }
        }
    }

    private fun delete(id: StationId, kind: ModelKind, notifyAs: StationId = id) {
        val file = fileFor(id, kind)
        if (!file.delete()) {
            if (file.exists()) throw IOException("Cannot remove $file")
            return
        }
        publishRevision(notifyAs)
        syncDirectory()
    }

    /** Stations with a catalog-permitted file of [kind], including unreadable records. */
    suspend fun storedIds(kind: ModelKind): Set<StationId> = withContext(Dispatchers.IO) {
        idsOnDisk(kind).map { canonicalByLegacy[it] ?: it }.filterTo(mutableSetOf()) { permitted(it, kind) }
    }

    private fun idsOnDisk(kind: ModelKind): Set<StationId> {
        val ending = ".${kind.suffix}.json"
        val names = directory.list() ?: if (!directory.exists()) emptyArray()
            else throw IOException("Could not list stored models")
        return names.asSequence()
            .filter { it.endsWith(ending) && !it.startsWith(TEMPORARY_PREFIX) }
            .mapNotNull { decodeName(it.dropLast(ending.length))?.let(::StationId) }
            .toSet()
    }

    private fun fileFor(id: StationId, kind: ModelKind) = File(directory, "${encodeName(id.value)}.${kind.suffix}.json")

    // A temporary file left by a process that died mid-write is never renamed into place, so it is only clutter.
    private fun prepare() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create $directory")
        if (sweptTemporaries) return
        directory.listFiles { file -> file.name.startsWith(TEMPORARY_PREFIX) }?.forEach { it.delete() }
        sweptTemporaries = true
    }

    private suspend fun replace(id: StationId, target: File, bytes: ByteArray) {
        val temporary = File(directory, "$TEMPORARY_PREFIX${UUID.randomUUID()}")
        try {
            FileOutputStream(temporary).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            beforeCommit()
            currentCoroutineContext().ensureActive()
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            temporary.delete()
        }
        // Published before anything else can throw, so a caller cancelled from here on still notifies observers.
        publishRevision(id)
        afterCommit()
        syncDirectory()
    }

    // The rename is durable only once the directory entry is flushed; without it a power loss can undo the write.
    private fun syncDirectory() {
        try {
            val fd = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(fd) } finally { Os.close(fd) }
        } catch (error: ErrnoException) {
            throw IOException("Cannot sync $directory", error)
        }
    }

    // Test hooks on either side of the rename that replaces the old record.
    internal var beforeCommit: () -> Unit = {}
    internal var afterCommit: () -> Unit = {}

    companion object {
        const val SCHEMA_VERSION = 2
        const val VERSION_FIELD = "schemaVersion"
        const val STATION_FIELD = "stationId"
        private const val TEMPORARY_PREFIX = ".tmp-"

        private val currentKinds = listOf(ModelKind.CURRENT, ModelKind.ONLINE_WINDOW)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var shared: ModelStore? = null

        @Synchronized
        fun get(context: Context): ModelStore {
            shared?.let { return it }
            val app = context.applicationContext
            val dependents by lazy { derivedGatesByReference(app.assets) }
            val gates = BundledCurrentGates(app.assets)
            val catalog = BundledStationCatalog(app.assets)
            return ModelStore(File(app.noBackupFilesDir, "models"), currentTier = { id ->
                gates[id]?.let { if (it.online) ModelKind.ONLINE_WINDOW else ModelKind.CURRENT }
            }, legacyIds = catalog::legacyChsModelIds) { id, kind ->
                val affected = if (kind == ModelKind.TIDE) setOf(id) + dependents[id].orEmpty() else setOf(id)
                CalendarStateStore.get(app).invalidate(affected)
            }.also { store ->
                shared = store
                scope.launch { store.revision.collect { if (it > 0) WidgetRefreshWorker.refresh(app) } }
                scope.launch {
                    flow { emit(store.reconcileCurrentTiers()) }.retryAlertReads()
                        .catch { android.util.Log.e("ModelStore", "Could not reconcile current gate caches", it) }
                        .collect {}
                }
            }
        }

        internal fun decode(bytes: ByteArray, id: StationId): StoredModel {
            val record = try {
                JSONObject(String(bytes, Charsets.UTF_8))
            } catch (_: JSONException) {
                return StoredModel.Unavailable(StoredModel.Unavailable.Reason.CORRUPT)
            }
            val version = record.opt(VERSION_FIELD) as? Int
                ?: return StoredModel.Unavailable(StoredModel.Unavailable.Reason.CORRUPT)
            if (version !in 1..SCHEMA_VERSION) {
                return StoredModel.Unavailable(StoredModel.Unavailable.Reason.UNSUPPORTED_VERSION)
            }
            if (record.opt(STATION_FIELD) != id.value) {
                return StoredModel.Unavailable(StoredModel.Unavailable.Reason.WRONG_STATION)
            }
            // Android's parser accepts 1e309 as infinity, which toString() then cannot write.
            val text = record.toString() ?: return StoredModel.Unavailable(StoredModel.Unavailable.Reason.CORRUPT)
            return StoredModel.Ready(version, text)
        }

        // Station IDs hold '/' and ':'. Every byte outside [A-Za-z0-9_-] becomes %XX, so the name is one path
        // segment, never "." or "..", and decodes back to the exact ID.
        internal fun encodeName(id: String): String = buildString {
            for (byte in id.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() == '_' || c.toChar() == '-')) {
                    append(c.toChar())
                } else {
                    append('%').append(String.format(Locale.ROOT, "%02X", c))
                }
            }
        }

        internal fun decodeName(name: String): String? {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < name.length) {
                val c = name[i]
                if (c == '%') {
                    val hex = name.substring(i + 1, minOf(i + 3, name.length))
                    if (hex.length != 2) return null
                    out.write(hex.toIntOrNull(16) ?: return null)
                    i += 3
                } else {
                    out.write(c.code)
                    i++
                }
            }
            val id = out.toString(Charsets.UTF_8.name())
            return id.takeIf { encodeName(it) == name }
        }
    }
}
