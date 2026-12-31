import { useEffect, useRef, useState } from "react";
import { BrowserRouter, Navigate, NavLink, Route, Routes, useLocation } from "react-router-dom";
import { Compass, House, ListMusic, Radio as RadioIcon, Search as SearchIcon, Settings as SettingsIcon, Shield } from "lucide-react";
import { liveKey, session, useSession } from "./lib/session";
import { favoriteOf, playFavorite } from "./components/Favorite";
import { usePlayer } from "./player/player";
import { connect, useRemote } from "./player/connect";
import { PlayerBar, useKeyboardShortcuts } from "./components/PlayerBar";
import { Queue } from "./components/Queue";
import { Spinner, Toasts } from "./components/ui";
import { Artwork, Mosaic } from "./components/Artwork";
import { Login, safeReturn } from "./pages/Login";
import { ConnectApp } from "./pages/ConnectApp";
import { LinkDevice } from "./pages/LinkDevice";
import { Home } from "./pages/Home";
import { CuratedDetail, Discover } from "./pages/Discover";
import { Search } from "./pages/Search";
import { AlbumView, ArtistView } from "./pages/Browse";
import { PlaylistDetail, Playlists } from "./pages/Playlists";
import { History } from "./pages/History";
import { Wrapped } from "./pages/Wrapped";
import { Radio } from "./pages/Radio";
import { Listen } from "./pages/Listen";
import { NowPlaying } from "./pages/NowPlaying";
import { Settings } from "./pages/Settings";
import { Admin } from "./pages/Admin";

export function App() {
  useEffect(() => { void session.start(); }, []);
  return (
    <BrowserRouter>
      <Root />
      <Toasts />
    </BrowserRouter>
  );
}

function Root() {
  const loading = useSession((s) => s.loading);
  const user = useSession((s) => s.user);
  const location = useLocation();
  const here = `${location.pathname}${location.search}`;

  if (loading) return <div className="splash"><Spinner size={32} /></div>;
  if (location.pathname === "/login") return user ? <Navigate to={safeReturn(new URLSearchParams(location.search).get("return"))} replace /> : <Login />;
  if (!user) return <Navigate to={`/login?return=${encodeURIComponent(here)}`} replace />;
  if (location.pathname === "/connect-app") return <ConnectApp />;
  if (location.pathname === "/link") return <LinkDevice />;
  return <Shell />;
}

function Shell() {
  const user = useSession((s) => s.user)!;
  const playlists = useSession((s) => s.playlists);
  const stations = useSession((s) => s.topStations);
  const playingStation = usePlayer((s) => { const f = favoriteOf(s.queue[s.index]?.track); return f ? liveKey(f) : null; });
  const [queueOpen, setQueueOpen] = useState(false);
  const hasTrack = usePlayer((s) => s.index >= 0);
  const location = useLocation();
  const remote = useRemote();
  // Now playing has its own controls: the bar would be a second set (unless it's for another device).
  const barless = location.pathname === "/now-playing" && !remote;
  useKeyboardShortcuts();
  // This browser is one of the person's devices while it's open (see player/connect).
  useEffect(() => {
    connect.start();
    return () => connect.stop();
  }, []);
  useEffect(() => { if (location.pathname === "/now-playing") setQueueOpen(false); }, [location.pathname]);
  // A channel, station or Pandora station that starts playing is noted for "Your radio".
  const playingNow = usePlayer((s) => s.playing);
  const noted = useRef<string | null>(null);
  useEffect(() => {
    if (!playingStation || !playingNow || noted.current === playingStation) return;
    noted.current = playingStation;
    const { queue, index } = usePlayer.getState();
    const station = favoriteOf(queue[index]?.track);
    if (station) session.livePlayed(station);
  }, [playingStation, playingNow]);

  return (
    <div className={`shell ${queueOpen ? "with-queue" : ""} ${hasTrack ? "" : "no-track"} ${barless ? "is-barless" : ""}`}>
      <nav className="sidebar" aria-label="Main">
        <div className="brand">
          <img src="/icon.png" alt="" width={32} height={32} />
          <span>SuperAwesome<wbr />MagicalMusic</span>
        </div>
        <NavLink to="/" end className="nav-link"><House size={20} /> <span>Home</span></NavLink>
        <NavLink to="/search" className="nav-link"><SearchIcon size={20} /> <span>Search</span></NavLink>
        <NavLink to="/radio" className="nav-link"><RadioIcon size={20} /> <span>Radio</span></NavLink>
        <NavLink to="/playlists" className={({ isActive }) => `nav-link ${isActive || ["/history", "/wrapped"].includes(location.pathname) ? "active" : ""}`}>
          <ListMusic size={20} /> <span>Library</span>
        </NavLink>
        <NavLink to="/discover" className="nav-link"><Compass size={20} /> <span>Discover</span></NavLink>
        {stations.length > 0 && (
          <div className="sidebar-playlists sidebar-stations">
            <h3>Your radio</h3>
            {stations.map((s) => (
              <button key={liveKey(s)} className={`nav-playlist ${playingStation === liveKey(s) ? "active" : ""}`} onClick={() => void playFavorite(s)} title={`Play ${s.title}`}>
                <Artwork url={s.artworkUrl} size={32} />
                <span>{s.title}</span>
              </button>
            ))}
          </div>
        )}
        {playlists.length > 0 && (
          <div className="sidebar-playlists">
            <h3>Your playlists</h3>
            {playlists.map((p) => (
              <NavLink key={p.id} to={`/playlists/${p.id}`} className="nav-playlist">
                <Mosaic urls={p.artwork} size={32} />
                <span>{p.name}</span>
              </NavLink>
            ))}
          </div>
        )}
        <div className="sidebar-user">
          <span className="sidebar-name">{user.displayName}</span>
          {user.role === "ADMIN" && <NavLink to="/admin" className="icon-btn" aria-label="Admin" title="Admin"><Shield size={18} /></NavLink>}
          <NavLink to="/settings" className="icon-btn" aria-label="Settings" title="Settings"><SettingsIcon size={18} /></NavLink>
        </div>
      </nav>

      <main className="content">
        <Routes>
          <Route path="/" element={<HomeOrSearch />} />
          <Route path="/search" element={<Search />} />
          <Route path="/discover" element={<Discover />} />
          <Route path="/discover/:id" element={<CuratedDetail />} />
          <Route path="/artist" element={<ArtistView />} />
          <Route path="/album" element={<AlbumView />} />
          <Route path="/now-playing" element={<NowPlaying />} />
          <Route path="/radio" element={<Radio />} />
          <Route path="/listen" element={<Listen />} />
          <Route path="/playlists" element={<Playlists />} />
          <Route path="/playlists/:id" element={<PlaylistDetail />} />
          <Route path="/history" element={<History />} />
          <Route path="/wrapped" element={<Wrapped />} />
          <Route path="/settings" element={<Settings />} />
          {user.role === "ADMIN" && <Route path="/admin" element={<Admin />} />}
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </main>

      {queueOpen && <aside className="queue-panel" aria-label="Queue"><Queue onClose={() => setQueueOpen(false)} /></aside>}
      {!barless && <PlayerBar queueOpen={queueOpen} onToggleQueue={() => setQueueOpen((o) => !o)} />}
    </div>
  );
}

/** Searches were at the front page before (`/?q=…`): old links and bookmarks still work. */
function HomeOrSearch() {
  const { search } = useLocation();
  return new URLSearchParams(search).has("q") ? <Navigate to={`/search${search}`} replace /> : <Home />;
}
