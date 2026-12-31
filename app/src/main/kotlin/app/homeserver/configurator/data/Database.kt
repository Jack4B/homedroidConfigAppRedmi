package app.homeserver.configurator.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.homeserver.configurator.core.Redactor
import app.homeserver.configurator.scan.Ecosystem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

@Entity(tableName = "devices")
data class DeviceEntity(
    @PrimaryKey val id: String,
    val ip: String?,
    val mac: String?,
    val vendor: String?,
    val name: String,
    val model: String?,
    val detected: Ecosystem,
    val override: Ecosystem? = null,
    val ports: String = "",
    /** Identyfikator w protokole producenta: gwId Tuya, DID Xiaomi, id Yeelight. */
    val protocolId: String? = null,
    val protocolVersion: String? = null,
    val category: String? = null,
    val bleOnly: Boolean = false,
    val fromCloud: Boolean = false,
    val firstSeen: Long,
    val lastSeen: Long,
) {
    val ecosystem: Ecosystem get() = override ?: detected
    val openPorts: List<Int> get() = ports.split(',').mapNotNull { it.toIntOrNull() }
}

@Entity(tableName = "battery_samples")
data class BatterySample(
    @PrimaryKey val timestamp: Long,
    val percent: Int,
    val temperature: Float,
    val currentMa: Int,
    val charging: Boolean,
    /** Poziom oszacowany z napięcia, gdy [percent] wyraźnie mu przeczył. */
    val realPercent: Int? = null,
    /** Prąd i napięcie z [app.homeserver.configurator.battery.CellProbe]; plus ładuje. `null` bez roota albo na innym układzie. */
    val liveMa: Int? = null,
    val restMv: Int? = null,
    /** Co robił wtedy strażnik; `null`, gdy był wyłączony. */
    val phase: String? = null,
) {
    val level: Int get() = realPercent ?: percent
}

@Entity(tableName = "events")
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val tag: String,
    val message: String,
    val error: Boolean,
)

/** Jawna część profilu konta. Same dane logowania są wyłącznie w [SecretStore]. */
@Entity(tableName = "profiles")
data class ProfileEntity(
    @PrimaryKey val account: String,
    val lastTestOk: Boolean?,
    val lastTestMessage: String?,
    val lastTestAt: Long?,
)

@Dao
interface DeviceDao {
    @Query("SELECT * FROM devices ORDER BY detected, name")
    fun observe(): Flow<List<DeviceEntity>>

    @Query("SELECT * FROM devices")
    suspend fun all(): List<DeviceEntity>

    @Upsert
    suspend fun upsert(devices: List<DeviceEntity>)

    @Query("UPDATE devices SET `override` = :ecosystem WHERE id = :id")
    suspend fun setOverride(id: String, ecosystem: Ecosystem?)

    @Query("DELETE FROM devices WHERE id IN (:ids)")
    suspend fun delete(ids: List<String>)

    @Query("DELETE FROM devices")
    suspend fun clear()
}

@Dao
interface BatteryDao {
    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun insert(sample: BatterySample)

    @Query("SELECT * FROM battery_samples WHERE timestamp >= :since ORDER BY timestamp")
    fun observeSince(since: Long): Flow<List<BatterySample>>

    @Query("SELECT * FROM battery_samples WHERE timestamp >= :since ORDER BY timestamp")
    suspend fun since(since: Long): List<BatterySample>

    @Query("DELETE FROM battery_samples WHERE timestamp < :before")
    suspend fun prune(before: Long)
}

@Dao
interface EventDao {
    @Insert
    suspend fun insert(event: EventEntity)

    @Query("SELECT * FROM events ORDER BY id DESC LIMIT :limit")
    fun observe(limit: Int = 200): Flow<List<EventEntity>>

    @Query("SELECT * FROM events ORDER BY id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<EventEntity>

    @Query("DELETE FROM events WHERE id <= (SELECT MAX(id) FROM events) - 1000")
    suspend fun prune()
}

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profiles")
    fun observe(): Flow<List<ProfileEntity>>

    @Upsert
    suspend fun upsert(profile: ProfileEntity)

    @Query("DELETE FROM profiles WHERE account = :account")
    suspend fun delete(account: String)
}

@Database(
    entities = [DeviceEntity::class, BatterySample::class, EventEntity::class, ProfileEntity::class],
    version = 3,
    exportSchema = false,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun devices(): DeviceDao
    abstract fun battery(): BatteryDao
    abstract fun events(): EventDao
    abstract fun profiles(): ProfileDao

    companion object {
        val MIGRATIONS = arrayOf(
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) = db.execSQL("ALTER TABLE battery_samples ADD COLUMN realPercent INTEGER")
            },
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) =
                    listOf("liveMa INTEGER", "restMv INTEGER", "phase TEXT").forEach { db.execSQL("ALTER TABLE battery_samples ADD COLUMN $it") }
            },
        )
    }
}

/** Dziennik zdarzeń. Każdy wpis przechodzi przez [Redactor]; nic nie trafia do Logcata. */
class EventLog(private val dao: EventDao, private val scope: CoroutineScope) {
    fun info(tag: String, message: String) = write(tag, message, false)
    fun error(tag: String, message: String) = write(tag, message, true)

    private fun write(tag: String, message: String, error: Boolean) {
        val event = EventEntity(
            timestamp = System.currentTimeMillis(),
            tag = tag,
            message = Redactor.clean(message),
            error = error,
        )
        scope.launch {
            dao.insert(event)
            dao.prune()
        }
    }
}
