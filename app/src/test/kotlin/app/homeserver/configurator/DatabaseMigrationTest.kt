package app.homeserver.configurator

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.homeserver.configurator.data.AppDatabase
import app.homeserver.configurator.data.BatterySample
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Aktualizacja aplikacji nie może skasować historii ani zatrzymać strażnika na starej bazie. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApp::class, sdk = [34])
class DatabaseMigrationTest {
    @Test fun `history from version 1 survives`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = context.getDatabasePath("stara.db").also { it.parentFile?.mkdirs() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            V1.forEach(db::execSQL)
            db.execSQL("INSERT INTO battery_samples VALUES (1000, 99, 27.3, -3, 0)")
            db.execSQL("INSERT INTO events (timestamp, tag, message, error) VALUES (1000, 'Serwer', 'wpis', 0)")
            db.version = 1
        }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, "stara.db").addMigrations(*AppDatabase.MIGRATIONS).build()
        val new = BatterySample(2_000, 99, 27f, 0, false, realPercent = 83, liveMa = -12, restMv = 4_250, phase = "pauza")
        db.battery().insert(new)
        assertEquals(listOf(BatterySample(1_000, 99, 27.3f, -3, false), new), db.battery().since(0))
        assertEquals("wpis", db.events().recent(5).single().message)
        db.close()
    }

    private companion object {
        /** Schemat wydań do 1.4.1. */
        val V1 = listOf(
            "CREATE TABLE IF NOT EXISTS `devices` (`id` TEXT NOT NULL, `ip` TEXT, `mac` TEXT, `vendor` TEXT, `name` TEXT NOT NULL, `model` TEXT, `detected` TEXT NOT NULL, `override` TEXT, `ports` TEXT NOT NULL, `protocolId` TEXT, `protocolVersion` TEXT, `category` TEXT, `bleOnly` INTEGER NOT NULL, `fromCloud` INTEGER NOT NULL, `firstSeen` INTEGER NOT NULL, `lastSeen` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `battery_samples` (`timestamp` INTEGER NOT NULL, `percent` INTEGER NOT NULL, `temperature` REAL NOT NULL, `currentMa` INTEGER NOT NULL, `charging` INTEGER NOT NULL, PRIMARY KEY(`timestamp`))",
            "CREATE TABLE IF NOT EXISTS `events` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `timestamp` INTEGER NOT NULL, `tag` TEXT NOT NULL, `message` TEXT NOT NULL, `error` INTEGER NOT NULL)",
            "CREATE TABLE IF NOT EXISTS `profiles` (`account` TEXT NOT NULL, `lastTestOk` INTEGER, `lastTestMessage` TEXT, `lastTestAt` INTEGER, PRIMARY KEY(`account`))",
            "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)",
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '5484f90777897786359de50fb030973b')",
        )
    }
}
