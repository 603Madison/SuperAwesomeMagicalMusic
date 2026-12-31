import { Link, useNavigate } from "react-router-dom";
import { AudioLines, ChevronRight, ListMusic, Settings as SettingsIcon } from "lucide-react";
import { api } from "../lib/api";
import { plural, trackKey } from "../lib/format";
import { liveKey, useSession } from "../lib/session";
import type { Track } from "../lib/types";
import { isPersonal } from "../player/live";
import { usePlayer } from "../player/player";
import { Artwork, Mosaic } from "../components/Artwork";
import { CardRow } from "../components/Cards";
import { favoriteOf, playFavorite } from "../components/Favorite";
import { TrackList } from "../components/TrackList";
import { Button, Empty, useLoad } from "../components/ui";

const PLAYLISTS_SHOWN = 8;
const SONGS_SHOWN = 6;

/** The way in: the playlists used last, the radio listened to, and the last few songs. */
export function Home() {
  const navigate = useNavigate();
  const user = useSession((s) => s.user)!;
  const playlists = useSession((s) => s.playlists);
  const stations = useStations();
  const { data: listens } = useLoad(() => api.history(), []);
  const recent = (listens ?? []).filter((l, i, all) => all.findIndex((o) => trackKey(o.track) === trackKey(l.track)) === i).slice(0, SONGS_SHOWN);
  const nothing = !playlists.length && !stations.length && listens && !recent.length;

  return (
    <div className="page home">
      <header className="home-header">
        <h1>{greeting()}, {user.displayName.split(" ")[0]}</h1>
        <div className="home-tools">
          <Link to="/listen?start=1" className="icon-btn" aria-label="Listen: what's playing around you?" title="Listen: what's playing around you?"><AudioLines size={20} /></Link>
          <Link to="/settings" className="icon-btn home-settings" aria-label="Settings" title="Settings"><SettingsIcon size={20} /></Link>
        </div>
      </header>

      {playlists.length > 0 && (
        <section>
          <SectionHead title="Your playlists" to="/playlists" />
          <div className="tile-grid">
            {playlists.slice(0, PLAYLISTS_SHOWN).map((p) => (
              <Link key={p.id} to={`/playlists/${p.id}`} className="tile">
                <Mosaic urls={p.artwork} size={64} />
                <span className="tile-text">
                  <span className="tile-title">{p.name}</span>
                  <span className="tile-sub">{plural(p.count, "song")}</span>
                </span>
              </Link>
            ))}
          </div>
        </section>
      )}

      {stations.length > 0 && (
        <section>
          <SectionHead title="Your radio" to="/radio" />
          <CardRow>{stations.map((s) => <StationCard key={liveKey(s)} track={s} />)}</CardRow>
        </section>
      )}

      {recent.length > 0 && (
        <section>
          <SectionHead title="Recently played" to="/history" />
          <TrackList rows={recent.map((l) => ({ key: trackKey(l.track), track: l.track }))} />
        </section>
      )}

      {nothing && (
        <Empty icon={<ListMusic size={40} />} title="Nothing here yet">
          <p>Your playlists, radio stations and last songs show here once you've listened to something.</p>
          <Button variant="primary" onClick={() => navigate("/search")}>Find something to play</Button>
        </Empty>
      )}
    </div>
  );
}

/** Their own station first, then the channels and stations they listen to most and their favourites. */
function useStations(): Track[] {
  const top = useSession((s) => s.topStations);
  const favorites = useSession((s) => s.favorites);
  const { data: personal } = useLoad(() => api.personalStations(), []);
  const seen = new Set<string>();
  return [...(personal ?? []).filter((p) => p.ready).map((p) => p.track), ...top, ...favorites]
    .filter((t) => !seen.has(liveKey(t)) && seen.add(liveKey(t)))
    .slice(0, 12);
}

function StationCard({ track }: { track: Track }) {
  const current = usePlayer((s) => { const f = favoriteOf(s.queue[s.index]?.track); return !!f && liveKey(f) === liveKey(track); });
  return (
    <button className={`card card-button ${current ? "is-current" : ""}`} onClick={() => void playFavorite(track)} title={`Play ${track.title}`}>
      <Artwork url={track.artworkUrl} size={136} />
      <div className="card-title">{track.title}</div>
      <div className="card-sub">{isPersonal(track) ? "Made for you" : track.artist}</div>
    </button>
  );
}

function SectionHead({ title, to }: { title: string; to: string }) {
  return (
    <h2 className="section-title">
      <Link to={to} className="section-link">{title} <ChevronRight size={18} aria-hidden /></Link>
    </h2>
  );
}

function greeting(): string {
  const hour = new Date().getHours();
  return hour < 5 ? "Good night" : hour < 12 ? "Good morning" : hour < 18 ? "Good afternoon" : "Good evening";
}
