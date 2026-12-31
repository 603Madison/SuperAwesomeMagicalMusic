package com.music.server.db

/**
 * The database's tables, as a list of migrations. Each runs once, in order, and the database
 * remembers how many have run (SQLite's user_version); never edit one that has been released,
 * add another.
 */
object Schema {
    private val migrations: List<String> = listOf(
        // 1: accounts, sign-ins, settings, sources, playlists and listening history.
        """
        CREATE TABLE users (
            id TEXT PRIMARY KEY,
            username TEXT NOT NULL UNIQUE COLLATE NOCASE,
            display_name TEXT NOT NULL,
            password_hash TEXT,
            role TEXT NOT NULL,
            break_glass INTEGER NOT NULL DEFAULT 0,
            disabled INTEGER NOT NULL DEFAULT 0,
            oidc_issuer TEXT,
            oidc_subject TEXT,
            created_at INTEGER NOT NULL,
            last_login_at INTEGER,
            UNIQUE (oidc_issuer, oidc_subject)
        );
        CREATE TABLE sessions (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            last_seen_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL
        );
        CREATE INDEX sessions_user ON sessions(user_id);
        CREATE TABLE settings (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE sources (
            id TEXT PRIMARY KEY,
            owner_id TEXT REFERENCES users(id) ON DELETE CASCADE,
            kind TEXT NOT NULL,
            name TEXT NOT NULL,
            enabled INTEGER NOT NULL DEFAULT 1,
            position INTEGER NOT NULL DEFAULT 0,
            settings TEXT NOT NULL DEFAULT '{}',
            secrets TEXT,
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX sources_owner ON sources(owner_id);
        CREATE TABLE source_prefs (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            source_id TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
            hidden INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (user_id, source_id)
        );
        CREATE TABLE playlists (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            name TEXT NOT NULL,
            description TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL,
            revision INTEGER NOT NULL DEFAULT 1
        );
        CREATE INDEX playlists_user ON playlists(user_id);
        CREATE TABLE playlist_entries (
            playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
            entry_id TEXT NOT NULL,
            position INTEGER NOT NULL,
            track TEXT NOT NULL,
            added_at INTEGER NOT NULL,
            PRIMARY KEY (playlist_id, entry_id)
        );
        CREATE TABLE history (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            track TEXT NOT NULL,
            played_at INTEGER NOT NULL,
            listened_ms INTEGER NOT NULL DEFAULT 0,
            client TEXT NOT NULL DEFAULT ''
        );
        CREATE INDEX history_user_time ON history(user_id, played_at DESC);
        CREATE TABLE lidarr_requests (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            artist TEXT NOT NULL COLLATE NOCASE,
            source_id TEXT NOT NULL,
            status TEXT NOT NULL,
            detail TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, artist)
        );
        """,
        // 2: what a service keeps between sign-ins (SiriusXM's session), sealed like secrets.
        """
        CREATE TABLE source_state (
            source_id TEXT PRIMARY KEY REFERENCES sources(id) ON DELETE CASCADE,
            value TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        """,
        // 3: each person's favourite live channels and stations.
        """
        CREATE TABLE live_favorites (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            track TEXT NOT NULL,
            added_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, key)
        );
        """,
        // 4: when each playlist was last played, and the live channels and stations played (for
        // the sidebar's most-played ones).
        """
        ALTER TABLE playlists ADD COLUMN played_at INTEGER;
        CREATE TABLE live_plays (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            key TEXT NOT NULL,
            track TEXT NOT NULL,
            played_at INTEGER NOT NULL,
            plays INTEGER NOT NULL DEFAULT 1,
            PRIMARY KEY (user_id, key)
        );
        """,
        // 5: the live channel or station a listen was heard on (for Wrapped's stations).
        """
        ALTER TABLE history ADD COLUMN station TEXT;
        """,
        // 6: personal radio: what each person's stations played (to keep songs and artists apart)
        // and the thumbs given on them.
        """
        CREATE TABLE station_plays (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            station TEXT NOT NULL,
            song_key TEXT NOT NULL,
            artist_key TEXT NOT NULL,
            track TEXT NOT NULL,
            played_at INTEGER NOT NULL
        );
        CREATE INDEX station_plays_user ON station_plays (user_id, played_at);
        CREATE TABLE station_feedback (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            song_key TEXT NOT NULL,
            track TEXT NOT NULL,
            thumb INTEGER NOT NULL,
            at INTEGER NOT NULL,
            PRIMARY KEY (user_id, song_key)
        );
        """,
        // 7: songs Listen recognised (each person's Recently heard).
        """
        CREATE TABLE heard (
            id TEXT PRIMARY KEY,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            title TEXT NOT NULL,
            artist TEXT NOT NULL,
            album TEXT,
            artwork TEXT,
            song TEXT,
            via TEXT NOT NULL,
            link TEXT,
            at INTEGER NOT NULL
        );
        CREATE INDEX heard_user ON heard (user_id, at);
        """,
        // 8: shared playlists: the people a playlist is shared with (who can add, remove and
        // reorder its songs too), when each last played it, and who added each song.
        """
        CREATE TABLE playlist_members (
            playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            added_at INTEGER NOT NULL,
            played_at INTEGER,
            PRIMARY KEY (playlist_id, user_id)
        );
        CREATE INDEX playlist_members_user ON playlist_members (user_id);
        ALTER TABLE playlist_entries ADD COLUMN added_by TEXT;
        """,
        // 9: Lidarr gets the songs played, not only their artists: each song asked for (once per
        // person), when each album was last searched for (so Lidarr isn't asked again and again),
        // and the latest song's outcome on its artist's request.
        """
        CREATE TABLE lidarr_songs (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            song_key TEXT NOT NULL,
            artist TEXT NOT NULL,
            title TEXT NOT NULL,
            album TEXT,
            source_id TEXT NOT NULL,
            lidarr_album_id INTEGER,
            lidarr_album TEXT,
            status TEXT NOT NULL,
            detail TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (user_id, song_key)
        );
        CREATE TABLE lidarr_album_searches (
            source_id TEXT NOT NULL,
            album_id INTEGER NOT NULL,
            searched_at INTEGER NOT NULL,
            PRIMARY KEY (source_id, album_id)
        );
        ALTER TABLE lidarr_requests ADD COLUMN song_detail TEXT;
        """,
        // 10: scrobbling: each person's ListenBrainz, and the listens waiting to go there.
        """
        CREATE TABLE scrobble_accounts (
            user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
            url TEXT NOT NULL,
            token TEXT NOT NULL,
            username TEXT NOT NULL,
            local INTEGER NOT NULL DEFAULT 0,
            radio INTEGER NOT NULL DEFAULT 1,
            sent_at INTEGER,
            error TEXT,
            failures INTEGER NOT NULL DEFAULT 0,
            next_at INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE scrobbles (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            track TEXT NOT NULL,
            played_at INTEGER NOT NULL
        );
        CREATE INDEX scrobbles_user ON scrobbles (user_id, id);
        """,
        // 11: the playlists picked for each person (Discover).
        """
        CREATE TABLE curated (
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            id TEXT NOT NULL,
            made_at INTEGER NOT NULL,
            tracks TEXT NOT NULL,
            PRIMARY KEY (user_id, id)
        );
        """,
    )

    val version: Int get() = migrations.size

    fun migrate(db: Database) = db.blockingTx {
        val current = long("PRAGMA user_version").toInt()
        require(current <= migrations.size) {
            "This database was made by a newer SuperAwesomeMagicalMusic server (schema $current); update the server"
        }
        migrations.drop(current).forEach { migration ->
            migration.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach(::execute)
        }
        execute("PRAGMA user_version = ${migrations.size}")
    }
}
