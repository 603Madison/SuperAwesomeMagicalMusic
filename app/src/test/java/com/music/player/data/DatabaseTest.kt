package com.music.player.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.music.player.model.SourceType
import com.music.player.model.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DatabaseTest {
    @get:Rule
    val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    @Test
    fun `version 1 playlists survive the upgrade and have no owner`() {
        migrations.createDatabase(DB, 1).use { db ->
            db.execSQL("INSERT INTO playlists (id, name, createdAt, updatedAt, deleted) VALUES ('p1', 'Road Trip', 1, 2, 0)")
        }
        migrations.runMigrationsAndValidate(DB, 3, true, AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3).use { db ->
            db.query("SELECT name, ownerId FROM playlists").use { cursor ->
                cursor.moveToFirst()
                assertEquals("Road Trip", cursor.getString(0))
                assertEquals(true, cursor.isNull(1))
            }
            db.query("SELECT COUNT(*) FROM lidarr_requests").use { cursor ->
                cursor.moveToFirst()
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    @Test
    fun `version 2 downloads keep their files and playlists start not kept`() {
        migrations.createDatabase(DB, 2).use { db ->
            db.execSQL("INSERT INTO playlists (id, name, createdAt, updatedAt, deleted, ownerId) VALUES ('p1', 'Mix', 1, 2, 0, NULL)")
            db.execSQL(
                "INSERT INTO downloads (trackKey, track_source, track_sourceId, track_title, track_artist, status, progress, " +
                    "filePath, sizeBytes, createdAt) VALUES ('YOUTUBE_MUSIC:1', 'YOUTUBE_MUSIC', '1', 'Song', 'Artist', 'COMPLETED', 1.0, '/f.webm', 10, 1)",
            )
        }
        migrations.runMigrationsAndValidate(DB, 3, true, AppDatabase.MIGRATION_2_3).use { db ->
            db.query("SELECT keepDownloaded FROM playlists").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            db.query("SELECT filePath, autoDownloaded, kbps FROM downloads").use {
                it.moveToFirst()
                assertEquals("/f.webm", it.getString(0))
                assertEquals(0, it.getInt(1))
                assertEquals(true, it.isNull(2))
            }
        }
    }

    @Test
    fun `each user only sees their own playlists, and signing in adopts unowned ones`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dao = db.playlists()
        val track = Track(SourceType.JELLYFIN, "1", "Song", "Artist")
        dao.replace(PlaylistEntity("local", "Before sign-in", createdAt = 0, updatedAt = 0), listOf(PlaylistEntryEntity("local", 0, track)))
        dao.upsert(PlaylistEntity("other", "Someone else's", createdAt = 0, updatedAt = 0, ownerId = "user-b"))

        assertEquals(listOf("Before sign-in"), dao.observeSummaries(null).first().map { it.name })
        dao.adoptUnowned("user-a")
        assertEquals(listOf("Before sign-in"), dao.observeSummaries("user-a").first().map { it.name })
        assertEquals(1, dao.observeSummaries("user-a").first().single().trackCount)
        assertEquals(emptyList<String>(), dao.observeSummaries(null).first().map { it.name })
        assertEquals(listOf("Someone else's"), dao.active("user-b").map { it.name })
        db.close()
    }

    private companion object {
        const val DB = "migration-test"
    }

    @Test
    fun `version 3 upgrades to 4 with empty history, scrobble, lidarr and cache tables`() {
        migrations.createDatabase(DB, 3).use { db ->
            db.execSQL("INSERT INTO playlists (id, name, createdAt, updatedAt, deleted, ownerId, keepDownloaded) VALUES ('p1', 'Mix', 1, 2, 0, NULL, 0)")
        }
        migrations.runMigrationsAndValidate(DB, 4, true, AppDatabase.MIGRATION_3_4).use { db ->
            listOf("history", "pending_scrobbles", "lidarr_added", "cached_copies").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table").use { cursor ->
                    cursor.moveToFirst()
                    assertEquals(0, cursor.getInt(0))
                }
            }
            db.query("SELECT name FROM playlists").use { cursor ->
                cursor.moveToFirst()
                assertEquals("Mix", cursor.getString(0))
            }
        }
    }

    @Test
    fun `version 4 lidarr requests stay queued, with no album, in 5`() {
        migrations.createDatabase(DB, 4).use { db ->
            db.execSQL(
                "INSERT INTO lidarr_requests (artistKey, artistName, trackTitle, requestedAt, attempts) " +
                    "VALUES ('daft punk', 'Daft Punk', 'Get Lucky', 1, 0)",
            )
        }
        migrations.runMigrationsAndValidate(DB, 5, true, AppDatabase.MIGRATION_4_5).use { db ->
            db.query("SELECT artistName, trackTitle, trackAlbum FROM lidarr_requests").use { cursor ->
                cursor.moveToFirst()
                assertEquals("Daft Punk", cursor.getString(0))
                assertEquals("Get Lucky", cursor.getString(1))
                assertEquals(true, cursor.isNull(2))
            }
        }
    }

    @Test
    fun `version 5 playlists haven't been played yet in 6, and playing one puts it first`() {
        migrations.createDatabase(DB, 5).use { db ->
            db.execSQL("INSERT INTO playlists (id, name, createdAt, updatedAt, deleted, keepDownloaded) VALUES ('a', 'Autumn', 1, 20, 0, 0), ('w', 'Winter', 1, 10, 0, 0)")
        }
        migrations.runMigrationsAndValidate(DB, 6, true, AppDatabase.MIGRATION_5_6).use { db ->
            db.query("SELECT name, playedAt FROM playlists ORDER BY MAX(playedAt, updatedAt) DESC").use { cursor ->
                cursor.moveToFirst()
                assertEquals("Autumn", cursor.getString(0))
                assertEquals(0L, cursor.getLong(1))
            }
            db.execSQL("UPDATE playlists SET playedAt = 30 WHERE id = 'w'")
            db.query("SELECT name FROM playlists ORDER BY MAX(playedAt, updatedAt) DESC").use { cursor ->
                cursor.moveToFirst()
                assertEquals("Winter", cursor.getString(0))
            }
        }
    }
}
