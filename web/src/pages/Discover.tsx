import { useEffect, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import { Compass, ListPlus } from "lucide-react";
import { api } from "../lib/api";
import { longDuration, plural, trackKey } from "../lib/format";
import { session } from "../lib/session";
import { player } from "../player/player";
import { CardRow, CuratedCard, CuratedCover } from "../components/Cards";
import { PlayButtons, TrackList } from "../components/TrackList";
import { Button, Empty, errorToast, PageHeader, Spinner, toast, useLoad } from "../components/ui";

/** Playlists the server makes: for this person, and every decade's and year's top hits. */
export function Discover() {
  const { data, error, loading, reload } = useLoad(() => api.discover(), []);
  // Lists being picked fill in by themselves (the page is looked at again a few times).
  const looks = useRef(0);
  const waiting = data?.some((s) => s.playlists.some((p) => p.count == null)) ?? false;
  useEffect(() => {
    if (!waiting || looks.current >= 8) return;
    const timer = window.setTimeout(() => { looks.current++; reload(); }, 4000);
    return () => window.clearTimeout(timer);
  }, [data, waiting, reload]);

  if (loading && !data) return <div className="center-pad"><Spinner /></div>;
  if (error && !data) return <Empty title="Couldn't open Discover">{error}</Empty>;
  return (
    <div className="page">
      <PageHeader title="Discover" subtitle="Playlists made from what you love, and the biggest songs of every year" />
      {!data?.some((s) => s.playlists.some((p) => p.kind === "personal")) && (
        <Empty icon={<Compass size={40} />} title="Yours are on the way">Listen to some music, and playlists made for you show up here.</Empty>
      )}
      {(data ?? []).map((section) => (
        <section key={section.title}>
          <h2 className="section-title">{section.title}</h2>
          <CardRow>{section.playlists.map((p) => <CuratedCard key={p.id} playlist={p} />)}</CardRow>
        </section>
      ))}
    </div>
  );
}

export function CuratedDetail() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const { data, error, loading } = useLoad(() => api.curated(id), [id]);
  const [saving, setSaving] = useState(false);

  if (loading) return <div className="center-pad"><Spinner /> Picking the songs…</div>;
  if (error || !data) return <Empty title="Couldn't open this playlist">{error}</Empty>;
  const { summary, tracks } = data;
  const save = async () => {
    setSaving(true);
    try {
      const made = await api.createPlaylist(summary.name, tracks);
      void session.refreshPlaylists();
      toast(`Saved “${made.summary.name}” to your playlists`);
      navigate(`/playlists/${made.summary.id}`);
    } catch (e) {
      errorToast(e);
      setSaving(false);
    }
  };
  return (
    <div className="page">
      <div className="playlist-hero">
        <CuratedCover playlist={summary} size={200} />
        <div className="playlist-hero-text">
          <span className="eyebrow">{summary.kind === "personal" ? "Made for you" : "Top hits"}</span>
          <h1>{summary.name}</h1>
          <p className="muted">{summary.description}</p>
          <p className="muted">{plural(tracks.length, "song")}{summary.durationMs ? ` · ${longDuration(summary.durationMs)}` : ""}</p>
          <PlayButtons tracks={tracks}>
            <Button variant="ghost" onClick={() => { player.addToQueue(tracks); toast("Added to the queue"); }} disabled={!tracks.length}>Add to queue</Button>
            <Button variant="ghost" busy={saving} onClick={() => void save()} disabled={!tracks.length}><ListPlus size={16} /> Save to my playlists</Button>
          </PlayButtons>
        </div>
      </div>
      {!tracks.length && <Empty title="Nothing to put here yet">It fills up as you listen to more music.</Empty>}
      <TrackList numbered rows={tracks.map((t, i) => ({ key: `${i}:${trackKey(t)}`, track: t }))} />
    </div>
  );
}
