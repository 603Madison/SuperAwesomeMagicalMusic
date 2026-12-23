import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { Bot, Copy, LogOut, Monitor, MonitorSmartphone, Smartphone } from "lucide-react";
import { api } from "../lib/api";
import { when } from "../lib/format";
import type { Scrobbling } from "../lib/types";
import { session, useSession } from "../lib/session";
import { PALETTES, QUALITY_STEPS, qualityLabel, usePrefs } from "../player/prefs";
import { SourcesSection } from "../components/Sources";
import { Button, errorToast, Field, IconButton, PageHeader, Spinner, toast, Toggle, useLoad } from "../components/ui";

export function Settings() {
  const user = useSession((s) => s.user)!;
  // A new connector link shows in the list of sign-ins at once.
  const [signIns, setSignIns] = useState(0);
  return (
    <div className="page settings">
      <PageHeader title="Settings" />

      <section className="panel">
        <h2>Sources</h2>
        <p className="muted">Where your music comes from. Searches ask all of them; playback prefers your library, then the best copy within your quality setting.</p>
        <SourcesSection scope="personal" />
      </section>

      <section className="panel">
        <h2>Playback in this browser</h2>
        <PlaybackSettings />
      </section>

      <section className="panel">
        <h2>Appearance in this browser</h2>
        <AppearanceSettings />
      </section>

      <section className="panel">
        <h2>Account</h2>
        <Profile />
        {user.hasPassword && <PasswordChange />}
        {user.oidc && !user.hasPassword && <p className="muted">You sign in through single sign-on; your password is managed there.</p>}
      </section>

      <section className="panel">
        <h2>Signed in on</h2>
        <Devices key={signIns} />
      </section>

      <section className="panel">
        <h2>Scrobbling</h2>
        <ScrobblingSettings />
      </section>

      <section className="panel">
        <h2>Claude connector</h2>
        <ClaudeConnector onMade={() => setSignIns((n) => n + 1)} />
      </section>

      <section className="panel">
        <h2>Lidarr</h2>
        <LidarrRequests />
      </section>

      <About />
    </div>
  );
}

function PlaybackSettings() {
  const prefs = usePrefs();
  return (
    <div className="form-stack">
      <Field label="Quality" help="Songs above this are converted down (or a smaller copy is picked). Original plays your files untouched.">
        <select value={prefs.kbps} onChange={(e) => usePrefs.setState({ kbps: Number(e.target.value) })}>
          {QUALITY_STEPS.map((k) => <option key={k} value={k}>{qualityLabel(k)}</option>)}
        </select>
      </Field>
      <Toggle label="Even out volume" help="Songs from different services play at about the same loudness." checked={prefs.levelling} onChange={(levelling) => usePrefs.setState({ levelling })} />
      <Toggle label="The DJ talks" help="On your own stations (Radio › Made for you), the DJ introduces songs and gives the time, over the music. Off: what it says is only shown." checked={prefs.djVoice} onChange={(djVoice) => usePrefs.setState({ djVoice })} />
      <Toggle label="Compare every service for the best copy" help="Starts songs a moment later, but asks every service and picks the best copy that fits your quality setting." checked={prefs.thorough} onChange={(thorough) => usePrefs.setState({ thorough })} />
    </div>
  );
}

function AppearanceSettings() {
  const boldText = usePrefs((p) => p.boldText);
  const palette = usePrefs((p) => p.palette);
  const scheme = usePrefs((p) => p.scheme);
  return (
    <div className="form-stack">
      <Field label="Theme">
        <div className="theme-picker" role="radiogroup" aria-label="Theme">
          {PALETTES.map((p) => (
            <button
              key={p.id}
              type="button"
              role="radio"
              aria-checked={palette === p.id}
              className={`theme-choice ${palette === p.id ? "is-selected" : ""}`}
              onClick={() => usePrefs.setState({ palette: p.id })}
            >
              <span className="theme-swatch" style={{ background: `linear-gradient(135deg, ${p.swatch[0]} 0 50%, ${p.swatch[1]} 50% 100%)` }} />
              {p.name}
            </button>
          ))}
        </div>
      </Field>
      <Field label="Style">
        <select value={scheme} onChange={(e) => usePrefs.setState({ scheme: e.target.value as "system" | "light" | "dark" })}>
          <option value="system">As the system is</option>
          <option value="light">Light</option>
          <option value="dark">Dark</option>
        </select>
      </Field>
      <Toggle label="Bold text" help="All text in Lexend Bold, the way a phone's Bold text setting draws it." checked={boldText} onChange={(boldText) => usePrefs.setState({ boldText })} />
    </div>
  );
}

function Profile() {
  const user = useSession((s) => s.user)!;
  const [name, setName] = useState(user.displayName);
  const [busy, setBusy] = useState(false);
  return (
    <form className="inline-form" onSubmit={async (e) => {
      e.preventDefault();
      setBusy(true);
      try { session.setUser(await api.updateProfile(name)); toast("Saved"); } catch (err) { errorToast(err); }
      setBusy(false);
    }}>
      <Field label="Name" help={`Username: ${user.username}${user.role === "ADMIN" ? " · Admin" : ""}`}>
        <input value={name} onChange={(e) => setName(e.target.value)} maxLength={64} />
      </Field>
      <Button busy={busy} disabled={name.trim() === user.displayName} type="submit">Save</Button>
    </form>
  );
}

function PasswordChange() {
  const [current, setCurrent] = useState("");
  const [next, setNext] = useState("");
  const [busy, setBusy] = useState(false);
  return (
    <form className="form-stack" onSubmit={async (e) => {
      e.preventDefault();
      setBusy(true);
      try {
        await api.changePassword(current, next);
        setCurrent("");
        setNext("");
        toast("Password changed. Other devices were signed out.");
      } catch (err) { errorToast(err); }
      setBusy(false);
    }}>
      <h3>Change password</h3>
      <div className="two-col">
        <Field label="Current password"><input type="password" autoComplete="current-password" value={current} onChange={(e) => setCurrent(e.target.value)} required /></Field>
        <Field label="New password" help="At least 8 characters."><input type="password" autoComplete="new-password" value={next} onChange={(e) => setNext(e.target.value)} minLength={8} required /></Field>
      </div>
      <div><Button busy={busy} type="submit">Change password</Button></div>
    </form>
  );
}

function Devices() {
  const navigate = useNavigate();
  const { data, error, loading, setData } = useLoad(() => api.sessions(), []);
  if (loading && !data) return <Spinner />;
  if (error) return <div className="notice notice-error">{error}</div>;
  return (
    <>
      <ul className="device-list">
        {(data ?? []).map((s) => (
          <li key={s.id} className="device-row">
            {s.kind === "APP" ? <Smartphone size={20} /> : s.kind.startsWith("MCP") ? <Bot size={20} /> : <Monitor size={20} />}
            <div className="source-text">
              <div className="source-name">{s.name}{s.current && <span className="badge">This browser</span>}</div>
              <div className="source-sub">{s.kind.startsWith("MCP") ? "Link made" : "Signed in"} {when(s.createdAt)} · last used {when(s.lastSeenAt)}</div>
            </div>
            {!s.current && (
              <IconButton label={s.kind.startsWith("MCP") ? "Remove this connector link" : "Sign out this device"} onClick={async () => {
                try { await api.revokeSession(s.id); setData((data ?? []).filter((x) => x.id !== s.id)); } catch (e) { errorToast(e); }
              }}><LogOut size={18} /></IconButton>
            )}
          </li>
        ))}
      </ul>
      <div className="button-row">
        {/* A flip phone or anything awkward to type a password on shows a code to type here. */}
        <Button variant="tonal" onClick={() => navigate("/link")}><MonitorSmartphone size={18} /> Sign in a device with a code</Button>
        <Button variant="ghost" onClick={() => session.signOut()}><LogOut size={18} /> Sign out here</Button>
      </div>
    </>
  );
}

/**
 * A link that lets Claude look at this server (its status, warnings, SiriusXM's stream log, stream
 * tests, devices, search and history; it can't change anything), added in Claude as a custom
 * connector. Shown once; listed and removed with the sign-ins above.
 */
function ClaudeConnector({ onMade }: { onMade: () => void }) {
  const admin = useSession((s) => s.user)?.role === "ADMIN";
  const [link, setLink] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // An admin's link can see every account (their SiriusXM, devices, history), to troubleshoot anyone's.
  const [everyone, setEveryone] = useState(true);
  return (
    <div className="form-stack">
      <p className="muted">
        Lets Claude look at this server to help troubleshoot it: its status and recent warnings, SiriusXM's stream log, stream tests,
        your devices, search and your listening history. It can only look, never change anything, and sees only what your account sees.
        In Claude, add it under Settings › Connectors › Add custom connector.
      </p>
      {link ? (
        <>
          <div className="copy-row">
            <code>{link}</code>
            <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(link); toast("Copied"); }}><Copy size={16} /> Copy</Button>
          </div>
          <p className="muted">This link is the key: keep it private. It's shown only now; it's listed above as "Claude connector", where you can remove it.</p>
        </>
      ) : (
        <>
          {admin && (
            <Toggle
              checked={everyone}
              onChange={setEveryone}
              label="See every account"
              help="As an admin, the link can see every account's sources, SiriusXM, devices and listening history (and the server's log), to troubleshoot anyone's. Off: only yours."
            />
          )}
          <div>
            <Button busy={busy} onClick={async () => {
              setBusy(true);
              try { setLink((await api.mcpLink(admin && everyone)).url); onMade(); } catch (e) { errorToast(e); }
              setBusy(false);
            }}><Bot size={18} /> Make a connector link</Button>
          </div>
        </>
      )}
    </div>
  );
}

const LISTENBRAINZ = "https://api.listenbrainz.org";

/** What's listened to on any device, sent on to ListenBrainz (or a server with its API). */
function ScrobblingSettings() {
  const { data, error, setData } = useLoad(() => api.scrobbling(), []);
  const [token, setToken] = useState("");
  const [url, setUrl] = useState("");
  const [busy, setBusy] = useState(false);
  if (error) return <div className="notice notice-error">{error}</div>;
  if (!data) return <Spinner />;
  const apply = async (change: () => Promise<Scrobbling>, done?: string) => {
    setBusy(true);
    try { setData(await change()); setToken(""); if (done) toast(done); } catch (e) { errorToast(e); }
    setBusy(false);
  };
  if (data.connected) {
    return (
      <div className="form-stack">
        <p className="muted">
          What you listen to, on any device, goes to {data.username ? <strong>{data.username}</strong> : "your account"} on {data.url === LISTENBRAINZ ? "ListenBrainz" : data.url}.
          {data.lastSentAt ? ` Last sent ${when(data.lastSentAt)}.` : ""}
          {data.waiting > 0 ? ` ${data.waiting} waiting to be sent.` : ""}
        </p>
        {data.error && <div className="notice notice-error">{data.error}</div>}
        <Toggle label="Songs heard on live radio too" checked={data.radio} onChange={(radio) => void apply(() => api.setScrobbling({ radio }))} />
        <div><Button variant="ghost" busy={busy} onClick={() => apply(() => api.stopScrobbling(), "Disconnected")}>Disconnect</Button></div>
      </div>
    );
  }
  return (
    <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void apply(() => api.setScrobbling({ token, url: url || undefined }), "Connected"); }}>
      <p className="muted">
        Sends the songs you listen to, on every device signed in here, to your ListenBrainz profile.
        Your token is on <a href="https://listenbrainz.org/settings/" target="_blank" rel="noreferrer">ListenBrainz's settings page</a>.
      </p>
      <Field label="Token"><input type="password" autoComplete="off" value={token} onChange={(e) => setToken(e.target.value)} required /></Field>
      <Field label="Server" help="Leave empty for ListenBrainz itself, or the address of your own (Maloja, Koito).">
        <input value={url} onChange={(e) => setUrl(e.target.value)} placeholder={LISTENBRAINZ} />
      </Field>
      <div><Button busy={busy} disabled={!token.trim()} type="submit">Connect</Button></div>
    </form>
  );
}

function LidarrRequests() {
  const { data } = useLoad(() => api.lidarrRequests(), []);
  if (!data) return <Spinner />;
  if (!data.length) return <p className="muted">When you play songs that aren't in your library, their artists are added to Lidarr (if it's set up and adding is on). They'll show here.</p>;
  const labels = { added: "Added", present: "Already there", not_found: "Not found", failed: "Couldn't add" } as const;
  return (
    <ul className="device-list">
      {data.map((r) => (
        <li key={r.artist} className="device-row">
          <div className="source-text">
            <div className="source-name">{r.artist} <span className={`badge status-${r.status}`}>{labels[r.status]}</span></div>
            <div className="source-sub">{r.detail} · {when(r.updatedAt)}</div>
          </div>
        </li>
      ))}
    </ul>
  );
}

/** The app's name, the server's version, and where it's made (as the family's apps say it). */
function About() {
  const version = useSession((s) => s.config?.version);
  return (
    <section className="settings-about" aria-label="About">
      <img src="/icon.png" alt="" width={56} height={56} />
      <p className="settings-about-name">SuperAwesomeMagicalMusic</p>
      {version && <p className="settings-about-version">Version {version}</p>}
      <p className="settings-about-built">
        Built with <span className="settings-about-love" role="img" aria-label="love">{"\u2665\uFE0E"}</span> in New{"\u00a0"}Hampshire, USA
      </p>
    </section>
  );
}
