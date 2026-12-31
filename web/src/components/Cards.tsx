import { Link } from "react-router-dom";
import { Sparkles } from "lucide-react";
import { plural } from "../lib/format";
import type { AlbumSummary, ArtistSummary, CuratedSummary, PlaylistSummary } from "../lib/types";
import { Artwork, Mosaic } from "./Artwork";

export const artistLink = (artist: ArtistSummary) => `/artist?id=${encodeURIComponent(artist.id)}`;
export const artistNamed = (name: string) => `/artist?name=${encodeURIComponent(name)}`;
export const albumLink = (album: AlbumSummary) => `/album?id=${encodeURIComponent(album.id)}`;
export const albumNamed = (title: string, artist: string) => `/album?title=${encodeURIComponent(title)}&artist=${encodeURIComponent(artist)}`;

export function ArtistCard({ artist }: { artist: ArtistSummary }) {
  return (
    <Link to={artistLink(artist)} className="card artist-card">
      <Artwork url={artist.artworkUrl} size={160} className="round" />
      <div className="card-title">{artist.name}</div>
      <div className="card-sub">Artist</div>
    </Link>
  );
}

export function AlbumCard({ album, showArtist = true }: { album: AlbumSummary; showArtist?: boolean }) {
  const sub = [album.year, showArtist ? album.artist : null].filter(Boolean).join(" · ");
  return (
    <Link to={albumLink(album)} className="card">
      <Artwork url={album.artworkUrl} size={160} />
      <div className="card-title" title={album.title}>{album.title}</div>
      <div className="card-sub">{sub || "Album"}</div>
    </Link>
  );
}

export function PlaylistCard({ playlist, note }: { playlist: PlaylistSummary; note?: string }) {
  return (
    <Link to={`/playlists/${playlist.id}`} className="card">
      <Mosaic urls={playlist.artwork} size={160} />
      <div className="card-title" title={playlist.name}>{playlist.name}</div>
      <div className="card-sub">{note ?? plural(playlist.count, "song")}</div>
    </Link>
  );
}

/** A playlist the server makes. */
export function CuratedCard({ playlist }: { playlist: CuratedSummary }) {
  return (
    <Link to={`/discover/${encodeURIComponent(playlist.id)}`} className="card" title={playlist.description}>
      <CuratedCover playlist={playlist} size={160} />
      <div className="card-title">{playlist.name}</div>
      <div className="card-sub">{playlist.kind === "personal" ? "Made for you" : playlist.count != null ? plural(playlist.count, "song") : "Top hits"}</div>
    </Link>
  );
}

/** Its songs' covers, or for a year or decade, that large on its colours. */
export function CuratedCover({ playlist, size }: { playlist: CuratedSummary; size: number }) {
  if (!playlist.badge && playlist.artwork.length) return <Mosaic urls={playlist.artwork} size={size} />;
  const [from, to] = playlist.colors;
  return (
    <div className="artwork curated-cover" style={{ width: size, height: size, background: `linear-gradient(135deg, ${from}, ${to ?? from})` }}>
      {playlist.badge ? <span className={playlist.badge.length > 4 ? "curated-badge is-long" : "curated-badge"}>{playlist.badge}</span> : <Sparkles size={size * 0.32} aria-hidden />}
    </div>
  );
}

/** A row of cards that scrolls sideways. */
export function CardRow({ children }: { children: React.ReactNode }) {
  return <div className="card-row">{children}</div>;
}
