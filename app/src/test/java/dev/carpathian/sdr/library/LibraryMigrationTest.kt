package dev.carpathian.sdr.library

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import dev.carpathian.sdr.channels.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class LibraryMigrationTest {
    @Test fun actualV1FileUpgradesAndValidatesWithoutLosingChannelsZonesOrAssets() = upgrade(1)

    @Test fun actualV2FileUpgradesWithNullableZoomAndExistingSettingsIntact() = upgrade(2)

    @Test fun actualV3FileUpgradesWithNoLinkedDecoder() = upgrade(3)

    @Test fun actualV4FileUpgradesWithNoKeyReference() = upgrade(4)

    private fun upgrade(version: Int) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val name = "library-migration-${System.nanoTime()}.db"
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        val json =
            javaClass.classLoader!!
                .getResourceAsStream("dev.carpathian.sdr.channels.ChannelDatabase/$version.json")!!
                .bufferedReader()
                .use { JSONObject(it.readText()).getJSONObject("database") }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { old ->
            val entities = json.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val table = e.getString("tableName")
                old.execSQL(e.getString("createSql").replace("\${TABLE_NAME}", table))
                val indices = e.optJSONArray("indices") ?: org.json.JSONArray()
                for (j in 0 until indices.length()) old.execSQL(
                    indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table)
                )
            }
            val setup = json.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) old.execSQL(setup.getString(i))
            old.execSQL(
                "INSERT INTO channels (id,name,freqHz,mode,bandwidthHz,notes,favorite,squelchDbfs,gainIndex,sampleRate,agc,legacySnapshot) VALUES ('c','Radio',97400000,'WFM',200000,'notes',1,NULL,NULL,NULL,NULL,NULL)"
            )
            if (version >= 3) old.execSQL("UPDATE channels SET zoom=4.0")
            old.execSQL("INSERT INTO zones VALUES ('z','Local','local',0)")
            old.execSQL("INSERT INTO zone_channels VALUES ('z','c',0)")
            old.execSQL("INSERT INTO catalog_meta VALUES ('legacyImported','1')")
            old.execSQL(
                "INSERT INTO recordings (id,type,path,startedAt,durationS,freqHz,sampleRate,mode,satelliteId,channelId,sizeBytes,notes) VALUES ('r','AUDIO','audio/old.wav',1000,1.0,97400000,64000,'WFM',NULL,'c',128044,'recording notes')"
            )
            old.execSQL("INSERT INTO decoded VALUES ('d','r','SSTV','output.png',1000)")
            old.version = version
        }
        val upgraded =
            Room.databaseBuilder(context, ChannelDatabase::class.java, name)
                .addMigrations(
                    ChannelDatabase.MIGRATION_1_2,
                    ChannelDatabase.MIGRATION_2_3,
                    ChannelDatabase.MIGRATION_3_4,
                    ChannelDatabase.MIGRATION_4_5,
                )
                .allowMainThreadQueries()
                .build()
        try {
            upgraded.openHelper.writableDatabase // Runs Room migration and full schema validation.
            assertEquals("Radio", upgraded.catalog().channels().single().name)
            if (version >= 3) assertEquals(4f, upgraded.catalog().channels().single().zoom)
            else assertNull(upgraded.catalog().channels().single().zoom)
            assertNull(upgraded.catalog().channels().single().decoder)
            assertNull(upgraded.catalog().channels().single().dmrKeyRef)
            assertEquals("z", upgraded.catalog().links().single().zoneId)
            assertEquals("1", upgraded.catalog().meta("legacyImported"))
            val recording = upgraded.library().all().single()
            assertEquals("recording notes", recording.notes)
            assertEquals("c", recording.channelId)
            assertEquals("", recording.title)
            assertEquals("UNKNOWN", recording.source)
            assertNull(recording.deletedAt)
            upgraded.openHelper.readableDatabase
                .query("SELECT recordingId FROM decoded WHERE id='d'")
                .use {
                    assertTrue(it.moveToFirst())
                    assertEquals("r", it.getString(0))
                }
        } finally {
            upgraded.close()
            context.deleteDatabase(name)
        }
    }
}
