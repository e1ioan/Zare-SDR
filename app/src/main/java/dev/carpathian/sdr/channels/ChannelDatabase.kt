package dev.carpathian.sdr.channels

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.carpathian.sdr.core.*
import dev.carpathian.sdr.library.LibraryDao
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Entity(tableName = "channels")
data class ChannelEntity(
    @PrimaryKey val id: String,
    val name: String,
    val freqHz: Long,
    val mode: String,
    val bandwidthHz: Int,
    val notes: String,
    val favorite: Boolean,
    val squelchDbfs: Int?,
    val gainIndex: Int?,
    val sampleRate: Int?,
    val agc: Boolean?,
    val legacySnapshot: String?,
    val zoom: Float? = null,
    val decoder: String? = null,
    val dmrKeyRef: String? = null,
) {
    fun model() =
        Channel(
            id,
            name,
            freqHz,
            DemodMode.valueOf(mode),
            bandwidthHz,
            notes,
            favorite,
            squelchDbfs,
            gainIndex,
            sampleRate,
            agc,
            legacySnapshot,
            zoom,
            decoder,
            dmrKeyRef,
        )

    companion object {
        fun of(c: Channel) =
            with(c) {
                ChannelEntity(
                    id,
                    name,
                    freqHz,
                    mode.name,
                    bandwidthHz,
                    notes,
                    favorite,
                    squelchDbfs,
                    gainIndex,
                    sampleRate,
                    agc,
                    legacySnapshot,
                    zoom,
                    decoder,
                    dmrKeyRef,
                )
            }
    }
}

@Entity(tableName = "zones", indices = [Index(value = ["normalizedName"], unique = true)])
data class ZoneEntity(
    @PrimaryKey val id: String,
    val name: String,
    val normalizedName: String,
    val sortOrder: Int,
) {
    fun model() = ChannelZone(id, name, sortOrder)
}

@Entity(
    tableName = "zone_channels",
    primaryKeys = ["zoneId", "channelId"],
    indices = [Index("channelId")],
    foreignKeys =
        [
            ForeignKey(
                entity = ZoneEntity::class,
                parentColumns = ["id"],
                childColumns = ["zoneId"],
                onDelete = ForeignKey.CASCADE,
            ),
            ForeignKey(
                entity = ChannelEntity::class,
                parentColumns = ["id"],
                childColumns = ["channelId"],
                onDelete = ForeignKey.CASCADE,
            ),
        ],
)
data class ZoneChannelEntity(val zoneId: String, val channelId: String, val position: Int)

@Entity(
    tableName = "recordings",
    indices = [Index("channelId")],
    foreignKeys =
        [
            ForeignKey(
                entity = ChannelEntity::class,
                parentColumns = ["id"],
                childColumns = ["channelId"],
                onDelete = ForeignKey.SET_NULL,
            )
        ],
)
data class RecordingEntity(
    @PrimaryKey val id: String,
    val type: String,
    val path: String,
    val startedAt: Long,
    val durationS: Double,
    val freqHz: Long,
    val sampleRate: Int,
    val mode: String,
    val satelliteId: String?,
    val channelId: String?,
    val sizeBytes: Long,
    val notes: String,
    @ColumnInfo(defaultValue = "''") val title: String = "",
    @ColumnInfo(defaultValue = "0") val modifiedAt: Long = 0,
    @ColumnInfo(defaultValue = "''") val error: String = "",
    val deletedAt: Long? = null,
    @ColumnInfo(defaultValue = "'UNKNOWN'") val source: String = "UNKNOWN",
    @ColumnInfo(defaultValue = "0") val audioChannels: Int = 0,
)

@Entity(
    tableName = "decoded",
    indices = [Index("recordingId")],
    foreignKeys =
        [
            ForeignKey(
                entity = RecordingEntity::class,
                parentColumns = ["id"],
                childColumns = ["recordingId"],
                onDelete = ForeignKey.SET_NULL,
            )
        ],
)
data class DecodedEntity(
    @PrimaryKey val id: String,
    val recordingId: String?,
    val type: String,
    val path: String,
    val createdAt: Long,
)

@Entity(tableName = "catalog_meta")
data class CatalogMeta(@PrimaryKey val key: String, val value: String)

data class RecordingChannelLink(val id: String, val channelId: String?)

@Dao
interface ChannelDao {
    @Query("SELECT id,channelId FROM recordings WHERE channelId IN (:ids)")
    suspend fun recordingLinks(ids: List<String>): List<RecordingChannelLink>

    @Query("UPDATE recordings SET channelId=:channel WHERE id=:id AND channelId IS NULL")
    suspend fun restoreRecordingLink(id: String, channel: String)

    @Query("SELECT value FROM catalog_meta WHERE `key`='revision'") fun revision(): Flow<String?>

    @Query("SELECT * FROM channels") suspend fun channels(): List<ChannelEntity>

    @Query("SELECT * FROM zones ORDER BY sortOrder, name") suspend fun zones(): List<ZoneEntity>

    @Query("SELECT * FROM zone_channels ORDER BY position, channelId")
    suspend fun links(): List<ZoneChannelEntity>

    @Query("SELECT value FROM catalog_meta WHERE `key`=:key") suspend fun meta(key: String): String?

    @Upsert suspend fun channel(c: ChannelEntity)

    @Upsert suspend fun zone(z: ZoneEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun link(l: ZoneChannelEntity)

    @Upsert suspend fun meta(m: CatalogMeta)

    @Query("DELETE FROM channels WHERE id IN (:ids)") suspend fun deleteChannels(ids: List<String>)

    @Query("DELETE FROM zones WHERE id=:id") suspend fun deleteZone(id: String)

    @Query("DELETE FROM zone_channels WHERE zoneId=:zone AND channelId IN (:ids)")
    suspend fun unlink(zone: String, ids: List<String>)

    @Query("DELETE FROM zone_channels WHERE channelId=:channel")
    suspend fun unlinkAll(channel: String)

    @Query("UPDATE zone_channels SET position=:position WHERE zoneId=:zone AND channelId=:channel")
    suspend fun position(zone: String, channel: String, position: Int)
}

@Database(
    entities =
        [
            ChannelEntity::class,
            ZoneEntity::class,
            ZoneChannelEntity::class,
            RecordingEntity::class,
            DecodedEntity::class,
            CatalogMeta::class,
        ],
    version = 5,
    exportSchema = true,
)
abstract class ChannelDatabase : RoomDatabase() {
    abstract fun catalog(): ChannelDao

    abstract fun library(): LibraryDao

    companion object {
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE recordings ADD COLUMN title TEXT NOT NULL DEFAULT ''")
                    db.execSQL(
                        "ALTER TABLE recordings ADD COLUMN modifiedAt INTEGER NOT NULL DEFAULT 0"
                    )
                    db.execSQL("ALTER TABLE recordings ADD COLUMN error TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE recordings ADD COLUMN deletedAt INTEGER")
                    db.execSQL(
                        "ALTER TABLE recordings ADD COLUMN source TEXT NOT NULL DEFAULT 'UNKNOWN'"
                    )
                    db.execSQL(
                        "ALTER TABLE recordings ADD COLUMN audioChannels INTEGER NOT NULL DEFAULT 0"
                    )
                }
            }
        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE channels ADD COLUMN zoom REAL")
                }
            }
        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE channels ADD COLUMN decoder TEXT")
                }
            }
        val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE channels ADD COLUMN dmrKeyRef TEXT")
                }
            }
        @Volatile private var instance: ChannelDatabase? = null

        fun get(context: Context) =
            instance
                ?: synchronized(this) {
                    instance
                        ?: Room.databaseBuilder(
                                context.applicationContext,
                                ChannelDatabase::class.java,
                                "zare.db",
                            )
                            .addMigrations(
                                MIGRATION_1_2,
                                MIGRATION_2_3,
                                MIGRATION_3_4,
                                MIGRATION_4_5,
                            )
                            .build()
                            .also { instance = it }
                }
    }
}

/**
 * All edits and their revision notifications commit together; readers see one consistent catalog.
 */
class ChannelRepository(private val db: ChannelDatabase) {
    private val dao = db.catalog()
    val catalog = dao.revision().map { db.withTransaction { snapshot() } }

    private suspend fun snapshot() =
        ChannelCatalog(
            dao.channels().map { it.model() },
            dao.zones().map { it.model() },
            dao.links().map { ZoneLink(it.zoneId, it.channelId, it.position) },
            dao.meta("legacyImported") == "1",
        )

    private suspend fun changed() = dao.meta(CatalogMeta("revision", UUID.randomUUID().toString()))

    suspend fun initialize(legacy: List<StationPreset>, rawBackup: String?, warning: String?) =
        db.withTransaction {
            if (dao.meta("legacyImported") != "1") {
                // The original preference blob remains untouched, with a second durable backup.
                if (rawBackup != null) dao.meta(CatalogMeta("legacyBackup", rawBackup))
                if (warning != null) dao.meta(CatalogMeta("migrationWarning", warning))
                legacy.forEach { dao.channel(ChannelEntity.of(Channel.from(it))) }
                dao.meta(CatalogMeta("legacyImported", "1"))
                changed()
            }
        }

    suspend fun warning() = dao.meta("migrationWarning")

    suspend fun save(channel: Channel, zones: Set<String>, newZones: List<String> = emptyList()) =
        db.withTransaction {
            val existing = dao.zones()
            val existingIds = existing.map { it.id }.toSet()
            require(zones.all { it in existingIds }) { "A selected zone no longer exists" }
            val names = newZones.map(::validZoneName).distinctBy(::zoneKey)
            val byName = existing.associateBy { it.normalizedName }.toMutableMap()
            var order = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val created =
                names.map { name ->
                    byName
                        .getOrPut(zoneKey(name)) {
                            ZoneEntity(UUID.randomUUID().toString(), name, zoneKey(name), order++)
                                .also { dao.zone(it) }
                        }
                        .id
                }
            val links = dao.links()
            dao.channel(ChannelEntity.of(channel))
            dao.unlinkAll(channel.id)
            (zones + created).forEach { z ->
                dao.link(
                    ZoneChannelEntity(
                        z,
                        channel.id,
                        links.firstOrNull { it.zoneId == z && it.channelId == channel.id }?.position
                            ?: ((links.filter { it.zoneId == z }.maxOfOrNull { it.position }
                                ?: -1) + 1),
                    )
                )
            }
            changed()
        }

    suspend fun createZone(name: String): String =
        db.withTransaction {
            val value = validZoneName(name)
            val id = UUID.randomUUID().toString()
            require(dao.zones().none { it.normalizedName == zoneKey(value) }) {
                "A zone with that name already exists"
            }
            dao.zone(
                ZoneEntity(
                    id,
                    value,
                    zoneKey(value),
                    (dao.zones().maxOfOrNull { it.sortOrder } ?: -1) + 1,
                )
            )
            changed()
            id
        }

    suspend fun renameZone(id: String, name: String) =
        db.withTransaction {
            val value = validZoneName(name)
            val zone = dao.zones().firstOrNull { it.id == id } ?: error("Zone no longer exists")
            require(dao.zones().none { it.id != id && it.normalizedName == zoneKey(value) }) {
                "A zone with that name already exists"
            }
            dao.zone(zone.copy(name = value, normalizedName = zoneKey(value)))
            changed()
        }

    suspend fun reorderZones(ids: List<String>) =
        db.withTransaction {
            val zones = dao.zones()
            require(ids.toSet() == zones.map { it.id }.toSet() && ids.distinct().size == ids.size)
            ids.forEachIndexed { index, id ->
                dao.zone(zones.single { it.id == id }.copy(sortOrder = index))
            }
            changed()
        }

    suspend fun assign(ids: Set<String>, target: String, source: String? = null) =
        db.withTransaction {
            require(dao.zones().any { it.id == target }) { "Zone no longer exists" }
            require(dao.channels().map { it.id }.containsAll(ids)) { "A channel no longer exists" }
            if (source != null && source != target) dao.unlink(source, ids.toList())
            val links = dao.links().filter { it.zoneId == target }
            var position = (links.maxOfOrNull { it.position } ?: -1) + 1
            ids.forEach { dao.link(ZoneChannelEntity(target, it, position++)) }
            changed()
        }

    suspend fun reorder(zone: String, ids: List<String>) =
        db.withTransaction {
            val actual = dao.links().filter { it.zoneId == zone }.map { it.channelId }.toSet()
            require(ids.toSet() == actual && ids.distinct().size == ids.size) {
                "Zone changed; try again"
            }
            ids.forEachIndexed { index, id -> dao.position(zone, id, index) }
            changed()
        }

    data class ImportResult(val added: Int, val updated: Int, val skipped: Int)

    /** Preview must still match the database. No partially imported channels/zones escape. */
    suspend fun importCsv(
        document: ChannelCsv.Document,
        policy: ChannelCsv.Policy,
        target: String?,
        expected: ChannelCatalog,
    ): ImportResult =
        db.withTransaction {
            val current = snapshot()
            require(current.ready && current == expected) {
                "Channels changed while previewing. Review the refreshed preview and retry."
            }
            val plan = ChannelCsv.plan(document, current, policy)
            require(policy != ChannelCsv.Policy.UPDATE || plan.ambiguous == 0) {
                "Multiple existing channels match. Choose Skip or Keep both."
            }
            require(plan.operations.isNotEmpty()) { "Nothing to import" }
            require(target == null || current.zones.any { it.id == target }) {
                "Target zone no longer exists"
            }
            val zoneMap = dao.zones().associateBy { it.normalizedName }.toMutableMap()
            var sort = (zoneMap.values.maxOfOrNull { it.sortOrder } ?: -1) + 1
            val positions =
                current.links
                    .groupBy { it.zoneId }
                    .mapValues { (_, links) -> links.maxOf { it.position } + 1 }
                    .toMutableMap()
            val existingLinks = current.links.map { it.zoneId to it.channelId }.toMutableSet()
            val channels = current.channels.associateBy { it.id }
            for (op in plan.operations) {
                val row = op.row
                val old = op.existingId?.let { channels.getValue(it) }
                val channel =
                    old?.copy(
                        name = row.name,
                        freqHz = row.freqHz,
                        mode = row.mode,
                        bandwidthHz = row.bandwidthHz,
                        notes = row.notes,
                    )
                        ?: Channel(
                            UUID.randomUUID().toString(),
                            row.name,
                            row.freqHz,
                            row.mode,
                            row.bandwidthHz,
                            row.notes,
                        )
                dao.channel(ChannelEntity.of(channel))
                val zones =
                    row.zones
                        .map { name ->
                            zoneMap
                                .getOrPut(zoneKey(name)) {
                                    ZoneEntity(
                                        UUID.randomUUID().toString(),
                                        validZoneName(name),
                                        zoneKey(name),
                                        sort++,
                                    )
                                }
                                .also { dao.zone(it) }
                                .id
                        }
                        .toSet() + listOfNotNull(target)
                for (zone in zones) if (existingLinks.add(zone to channel.id)) {
                    val position = positions[zone] ?: 0
                    positions[zone] = position + 1
                    dao.link(ZoneChannelEntity(zone, channel.id, position))
                }
            }
            changed()
            ImportResult(plan.added, plan.updated, plan.skipped)
        }

    data class Deleted(
        val channels: List<ChannelEntity>,
        val zones: List<ZoneEntity>,
        val links: List<ZoneChannelEntity>,
        val recordingLinks: List<RecordingChannelLink> = emptyList(),
    )

    suspend fun deleteChannels(ids: Set<String>): Deleted =
        db.withTransaction {
            val undo =
                Deleted(
                    dao.channels().filter { it.id in ids },
                    emptyList(),
                    dao.links().filter { it.channelId in ids },
                    dao.recordingLinks(ids.toList()),
                )
            dao.deleteChannels(ids.toList())
            changed()
            undo
        }

    suspend fun deleteZone(id: String): Deleted =
        db.withTransaction {
            val undo =
                Deleted(
                    emptyList(),
                    dao.zones().filter { it.id == id },
                    dao.links().filter { it.zoneId == id },
                )
            dao.deleteZone(id)
            changed()
            undo
        }

    suspend fun restore(undo: Deleted) =
        db.withTransaction {
            undo.channels.forEach { dao.channel(it) }
            val used = dao.zones().map { it.normalizedName }.toSet()
            require(undo.zones.none { it.normalizedName in used }) {
                "That zone name is already in use; rename it before restoring"
            }
            undo.zones.forEach { dao.zone(it) }
            val channels = dao.channels().map { it.id }.toSet()
            val zones = dao.zones().map { it.id }.toSet()
            undo.links
                .filter { it.channelId in channels && it.zoneId in zones }
                .forEach { dao.link(it) }
            undo.recordingLinks.forEach { link ->
                link.channelId
                    ?.takeIf { it in channels }
                    ?.let { dao.restoreRecordingLink(link.id, it) }
            }
            changed()
        }
}
