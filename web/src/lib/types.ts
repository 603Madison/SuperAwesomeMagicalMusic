// The server's API, as the web player sees it (see server/src/main/kotlin).

export type SourceType = "JELLYFIN" | "QOBUZ" | "YOUTUBE_MUSIC" | "SIRIUSXM" | "RADIO" | "SUBSONIC";
export type SourceKind = "JELLYFIN" | "QOBUZ" | "YOUTUBE_MUSIC" | "LIDARR" | "SIRIUSXM" | "RADIO" | "TUNER" | "AUDD" | "SUBSONIC";
export type Role = "ADMIN" | "USER";

export interface Track {
  source: SourceType;
  sourceId: string;
  title: string;
  artist: string;
  album?: string;
  durationMs?: number;
  artworkUrl?: string;
  isrc?: string;
  /** The saved source the song came from. */
  via?: string;
}

export interface User {
  id: string;
  username: string;
  displayName: string;
  role: Role;
  breakGlass: boolean;
  disabled: boolean;
  oidc: boolean;
  hasPassword: boolean;
  createdAt: number;
  lastLoginAt?: number;
}

export interface SessionInfo {
  id: string;
  /** A browser, the app, or a Claude connector link (an admin's may see every account). */
  kind: "WEB" | "APP" | "MCP" | "MCP_ALL";
  name: string;
  createdAt: number;
  lastSeenAt: number;
  expiresAt: number;
  current: boolean;
}

export interface AuthConfig {
  serverName: string;
  version: string;
  localLogin: boolean;
  oidc?: { label: string };
  /** Whether apps may sign in with a ticket from SuperAwesomeMagicalOrchestrator. */
  orchestrator?: boolean;
}

export interface FieldSpec {
  key: string;
  label: string;
  type: "text" | "url" | "password" | "bool" | "select";
  required: boolean;
  secret: boolean;
  help?: string;
  options?: string[];
  default?: string;
}

export interface KindSpec {
  kind: SourceKind;
  label: string;
  description: string;
  fields: FieldSpec[];
}

export interface KindsResponse {
  kinds: KindSpec[];
  canAddPersonal: boolean;
  canAddGlobal: boolean;
}

export interface SourceView {
  id: string;
  kind: SourceKind;
  name: string;
  scope: "global" | "personal";
  enabled: boolean;
  hidden: boolean;
  editable: boolean;
  settings: Record<string, string | number | boolean>;
  secretsSet: string[];
}

/** A playlist kept on a Subsonic server, to import. */
export interface SourcePlaylist {
  id: string;
  name: string;
  songCount?: number;
  artworkUrl?: string;
}

export interface SearchGroup {
  sourceId: string;
  sourceName: string;
  kind: SourceKind;
  tracks: Track[];
  error?: string;
}

/** An artist, wherever they were found; [id] opens their page. */
export interface ArtistSummary {
  id: string;
  name: string;
  artworkUrl?: string;
}

/** An album, wherever it was found; [id] opens it, [artistId] its artist. */
export interface AlbumSummary {
  id: string;
  title: string;
  artist: string;
  artistId: string;
  year?: number;
  artworkUrl?: string;
  trackCount?: number;
}

export interface TopResult {
  kind: "artist" | "album" | "song";
  artist?: ArtistSummary;
  album?: AlbumSummary;
  track?: Track;
}

export interface SearchResults {
  query: string;
  top?: TopResult;
  songs: Track[];
  artists: ArtistSummary[];
  albums: AlbumSummary[];
  /** The person's own playlists with the words in their name. */
  playlists?: PlaylistSummary[];
  /** Playlists the server makes that it could mean ("2014": 2014's top hits). */
  curated?: CuratedSummary[];
}

/** A playlist the server makes. Its cover is its songs', or its badge ("80s") on its colours. */
export interface CuratedSummary {
  id: string;
  name: string;
  description: string;
  kind: "personal" | "decade" | "year";
  /** Null while its songs are being picked. */
  count?: number | null;
  durationMs?: number | null;
  artwork: string[];
  badge?: string | null;
  colors: string[];
}

export interface CuratedSection { title: string; playlists: CuratedSummary[] }
export interface CuratedPlaylist { summary: CuratedSummary; tracks: Track[] }

export interface ArtistPage {
  artist: ArtistSummary;
  topSongs: Track[];
  albums: AlbumSummary[];
  singles: AlbumSummary[];
}

export interface AlbumPage {
  album: AlbumSummary;
  tracks: Track[];
}

export interface ResolvedStream {
  track: Track;
  streamUrl: string;
  /** Live radio (no end, no seeking); set by the player, not the server. */
  live?: boolean;
  /** An HLS playlist rather than a plain file. */
  hls?: boolean;
  description: string;
  kbps?: number;
  withinCap: boolean;
  gainDb?: number;
  seekable: boolean;
  transcoded: boolean;
  extension: string;
}

export interface PlaylistSummary {
  id: string;
  name: string;
  description: string;
  count: number;
  durationMs: number;
  createdAt: number;
  updatedAt: number;
  revision: number;
  artwork: string[];
  /** When it was last played, on any of the person's devices. */
  playedAt?: number | null;
  /** How many of its songs weren't found (greyed out; looked for again every few hours). */
  missing?: number;
  /** Whether it's this person's own (false: someone shared it with them). */
  mine?: boolean;
  /** Whose it is, when it's someone else's. */
  owner?: PlaylistPerson | null;
  /** The people it's shared with (besides its owner); they add, remove and reorder songs too. */
  members?: PlaylistPerson[];
}

/** Someone on the server: who shares a playlist, or who it's shared with. */
export interface PlaylistPerson {
  id: string;
  username: string;
  name: string;
}

export interface PlaylistEntry {
  entryId: string;
  track: Track;
  addedAt: number;
  /** Who added it, on a shared playlist. */
  addedBy?: PlaylistPerson | null;
}

export interface Playlist {
  summary: PlaylistSummary;
  entries: PlaylistEntry[];
}

/** Sending what you listen to on to ListenBrainz. */
export interface Scrobbling {
  connected: boolean;
  url: string;
  username: string;
  radio: boolean;
  waiting: number;
  lastSentAt?: number;
  error?: string;
}

export interface Listen {
  track: Track;
  playedAt: number;
  listenedMs: number;
  client: string;
  /** The live channel or station it was heard on. */
  station?: string;
}

/** A year of listening (see the server's Wrapped). Minutes are listened time. */
export interface Wrapped {
  year: number;
  years: number[];
  soFar: boolean;
  listens: number;
  minutes: number;
  songs: number;
  artists: number;
  albums: number;
  days: number;
  topSongs: WrappedSong[];
  topArtists: WrappedArtist[];
  topAlbums: WrappedAlbum[];
  topStations: WrappedShare[];
  sources: WrappedShare[];
  devices: WrappedShare[];
  months: number[];
  hours: number[];
  weekdays: number[];
  biggestDay?: { date: string; minutes: number; listens: number } | null;
  longestStreak: number;
  firstSong?: WrappedSong | null;
  onRepeat?: { track: Track; plays: number; date: string } | null;
  discoveries: WrappedArtist[];
  newArtists: number;
  personality: { name: string; description: string };
}

export interface WrappedSong { track: Track; plays: number; minutes: number; firstPlayedAt?: number | null }
export interface WrappedArtist { name: string; plays: number; minutes: number; artworkUrl?: string | null; topSong?: string | null }
export interface WrappedAlbum { title: string; artist: string; plays: number; minutes: number; artworkUrl?: string | null }
export interface WrappedShare { name: string; minutes: number }

export interface LyricsView {
  lines: { timeMs?: number; text: string }[];
  source: string;
  synced: boolean;
}

export interface LidarrRequest {
  artist: string;
  status: "added" | "present" | "not_found" | "failed";
  detail: string;
  updatedAt: number;
}

export interface OidcSettings {
  enabled: boolean;
  issuer: string;
  clientId: string;
  scopes: string;
  buttonLabel: string;
  usernameClaim: string;
  groupsClaim: string;
  userGroup: string;
  adminGroup: string;
  autoCreateUsers: boolean;
}

export interface ServerSettings {
  serverName: string;
  publicUrl: string;
  localLogin: boolean;
  /** SuperAwesomeMagicalOrchestrator's address; blank: apps don't sign in through it. */
  orchestratorUrl?: string;
  allowPersonalSources: boolean;
  /** The server learns the Jellyfin libraries' songs, so Listen can recognise them. */
  learnLibrary: boolean;
  oidc: OidcSettings;
}

export interface AdminSettings {
  settings: ServerSettings;
  oidcClientSecretSet: boolean;
  redirectUri: string;
  fromEnvironment: string[];
  version: string;
}

export interface ChannelView {
  track: Track;
  number?: number;
  category: string;
  locked: boolean;
}

export interface NowView {
  title: string;
  artist: string;
  album?: string;
  artworkUrl?: string;
  startMs: number;
  durationMs: number;
  song?: Track;
  artistId?: string;
}

/** One of the person's own stations (their Radio, Rewind and Discovery). */
export interface PersonalStation {
  track: Track;
  kind: string;
  name: string;
  tagline: string;
  /** There's listening to make it from. */
  ready: boolean;
  /** What's on, while it's on the air. */
  onAir?: NowView;
}

export interface DjLine {
  id: string;
  text: string;
  /** When it's said, on the station's clock. */
  atMs: number;
}

/** What's on a personal station, what's coming up and what the DJ says. */
export interface PersonalNow {
  station: Track;
  now?: NowView;
  songKey?: string;
  thumb?: "UP" | "DOWN";
  next: NowView[];
  recent: NowView[];
  dj?: DjLine;
  welcome?: string;
  /** The server's clock, and how far behind it the station is heard. */
  serverTime: number;
  heardDelayMs: number;
  /** How far behind the station this player's stream is (when it said where it is). */
  behindMs?: number;
}

export interface ArtistView {
  id: string;
  name: string;
  artworkUrl?: string;
  stationId?: string;
  entityType: string;
}

export interface StationTracks {
  station: Track;
  tracks: Track[];
}

/** What Listen heard. */
export interface ListenResult {
  found: boolean;
  title?: string;
  artist?: string;
  album?: string;
  artworkUrl?: string;
  /** A copy that plays, from your sources. */
  song?: Track;
  /** Where the song was when the recording ended. */
  positionMs?: number;
  via?: "library" | "audd";
  link?: string;
  message?: string;
  heardId?: string;
  /** Not sure yet: sent back with the next, longer try. */
  candidate?: string;
}

/** A song Listen recognised (Recently heard). */
export interface Heard {
  id: string;
  title: string;
  artist: string;
  album?: string;
  artworkUrl?: string;
  song?: Track;
  via: string;
  link?: string;
  at: number;
}

export interface ListenStatus {
  learned: number;
  total: number;
  learning: boolean;
  enabled: boolean;
  libraries: boolean;
  audd: boolean;
}

/** A device waiting to be signed in with a code (the /link page). */
export interface DeviceRequest {
  userCode: string;
  deviceName: string;
  expiresIn: number;
}
