import { create } from "zustand";
import { api, ApiError, art } from "../lib/api";
import { isMissing, trackKey } from "../lib/format";
import type { PersonalNow, ResolvedStream, Track } from "../lib/types";
import { Leveller } from "./leveller";
import { asSong, isPersonal, liveStreamOf, splitRadioTitle, splitTwo, timeZone } from "./live";
import { usePrefs } from "./prefs";
import type Hls from "hls.js";

export interface QueueItem {
  id: string;
  track: Track;
}

export type Repeat = "off" | "all" | "one";

export interface PlayerState {
  queue: QueueItem[];
  /** The playing (or paused) song's place in the queue; -1 when nothing is queued. */
  index: number;
  playing: boolean;
  buffering: boolean;
  /** Seconds into the song. */
  position: number;
  duration: number;
  current: ResolvedStream | null;
  error: string | null;
  volume: number;
  muted: boolean;
  repeat: Repeat;
  /** When the sleep timer stops playback (epoch ms), or "track" for the end of this song. */
  sleepAt: number | "track" | null;
  /** What's on the live channel or station playing, when it says. */
  liveNow: LiveNow | null;
  /** What was on before, since it was tuned in (newest first). */
  liveHistory: LiveNow[];
  /** Thumbs given to Pandora station tracks, by track id. */
  thumbs: Record<string, "UP" | "DOWN">;
  /** On one of the person's own stations: what's coming up, and what the DJ says. */
  personal: PersonalNow | null;
  /** What the DJ is saying (or last said), to show as it's spoken. */
  djSaid: string | null;
}

export interface LiveNow {
  title: string;
  artist: string;
  artworkUrl?: string;
  /** The song, to save: it plays from your library or a streaming service. */
  song?: Track;
  album?: string;
  /** When the song started and how long it is (SiriusXM says; radio stations don't). */
  startMs?: number;
  durationMs?: number;
  /** When it was first heard here. */
  heardAt?: number;
}

export const usePlayer = create<PlayerState>(() => ({
  queue: [],
  index: -1,
  playing: false,
  buffering: false,
  position: 0,
  duration: 0,
  current: null,
  error: null,
  volume: 1,
  muted: false,
  repeat: "off",
  sleepAt: null,
  liveNow: null,
  liveHistory: [],
  thumbs: {},
  personal: null,
  djSaid: null,
}));

const set = usePlayer.setState;
const state = usePlayer.getState;

const audio = new Audio();
audio.preload = "auto";
const leveller = new Leveller(audio);

/** Seconds into the song where the current stream starts (streams that can't seek restart there). */
let offset = 0;
/** Ignores answers for songs that were skipped while being looked up. */
let loadToken = 0;
let consecutiveErrors = 0;
let hls: Hls | null = null;
const resolutions = new Map<string, { at: number; value: Promise<ResolvedStream> }>();

let newId = 0;
const itemOf = (track: Track): QueueItem => ({ id: `${Date.now().toString(36)}-${(newId++).toString(36)}`, track });

/** The codecs this browser plays, so the server only converts what it must. */
export const CODECS: string[] = (() => {
  const a = document.createElement("audio");
  const can = (type: string) => a.canPlayType(type) !== "";
  const codecs: string[] = [];
  if (can("audio/flac")) codecs.push("flac");
  if (can("audio/mpeg")) codecs.push("mp3");
  if (can('audio/mp4; codecs="mp4a.40.2"') && can("audio/aac")) codecs.push("aac");
  // YouTube's Opus comes in WebM, the server's in Ogg: both must play.
  if (can('audio/webm; codecs="opus"') && can('audio/ogg; codecs="opus"')) codecs.push("opus");
  if (can('audio/ogg; codecs="vorbis"')) codecs.push("vorbis");
  if (can('audio/mp4; codecs="alac"')) codecs.push("alac");
  if (can("audio/wav")) codecs.push("wav");
  return codecs;
})();

function resolve(track: Track): Promise<ResolvedStream> {
  const { kbps, thorough } = usePrefs.getState();
  const key = `${trackKey(track)}|${kbps}|${thorough}`;
  const cached = resolutions.get(key);
  if (cached && Date.now() - cached.at < 30 * 60_000) return cached.value;
  const value = api.resolve(track, kbps, CODECS, thorough);
  value.catch(() => resolutions.delete(key));
  resolutions.set(key, { at: Date.now(), value });
  if (resolutions.size > 200) resolutions.delete(resolutions.keys().next().value!);
  return value;
}

// ---- Listening history ----

let listenedMs = 0;
let lastTick = 0;
let reported = false;
/** Live radio: [listenedMs] when what's on last changed. */
let liveMark = 0;

function reportListen() {
  const { current, queue, index } = state();
  const item = queue[index];
  if (!item) return;
  if (current?.live) {
    endLiveStretch();
    return;
  }
  if (reported) return;
  const length = (item.track.durationMs ?? 0) || state().duration * 1000;
  // Counted like a scrobble: half the song, or four minutes, but at least 30 seconds.
  const needed = Math.max(30_000, Math.min(length / 2 || 30_000, 240_000));
  if (listenedMs < needed) return;
  reported = true;
  const track = asSong(current?.track ?? item.track);
  // Whole milliseconds: the time heard is added up from performance.now(), which has fractions,
  // and the server takes these as integers (a fraction got the listen refused).
  const ms = Math.round(listenedMs);
  api.addListens([{ track, playedAt: Date.now() - ms, listenedMs: ms, client: "web" }]).catch(() => undefined);
}

/**
 * Live radio counts too (for Wrapped): what was heard since what's on last changed, at least 30
 * seconds of it, as a listen of that song, or of the channel or station itself when the song isn't
 * known (talk, or a station that only sends a title), kept with the channel's name.
 */
function endLiveStretch() {
  const { current, queue, index, liveNow } = state();
  const item = queue[index];
  if (!item || !current?.live) return;
  const ms = Math.round(listenedMs - liveMark);
  liveMark = listenedMs;
  if (ms < 30_000) return;
  const track = liveNow?.song ? asSong(liveNow.song) : item.track;
  api.addListens([{ track, playedAt: Date.now() - ms, listenedMs: ms, client: "web", station: item.track.title }]).catch(() => undefined);
}

// ---- Loading and playing ----

/** [again]: the same song, picked up after its stream was lost (still the same listen). */
async function load(index: number, autoplay: boolean, startAt = 0, again = false) {
  const item = state().queue[index];
  if (!item) return;
  if (retryTimer != null) clearTimeout(retryTimer);
  retryTimer = null;
  if (!again) {
    reportListen();
    listenedMs = 0;
    liveMark = 0;
    reported = false;
    retries = 0;
  }
  const token = ++loadToken;
  audio.pause();
  set({ index, current: null, buffering: true, error: null, position: startAt, duration: (item.track.durationMs ?? 0) / 1000, playing: autoplay, liveNow: null, liveHistory: [], personal: null, djSaid: null });
  quiet();
  try {
    const live = liveStreamOf(item.track);
    const resolved: ResolvedStream = live
      ? { track: item.track, streamUrl: live.url, description: live.description, seekable: !live.live, transcoded: false, withinCap: true, extension: "", live: live.live, hls: live.hls }
      : await resolve(item.track);
    if (token !== loadToken) return;
    let src = resolved.streamUrl;
    offset = 0;
    // One of the person's own stations: tuned in with an id, so the server can say what this player hears.
    personalListener = live?.kind === "personal" ? Math.random().toString(36).slice(2, 12) : null;
    if (personalListener) src += `&listener=${personalListener}`;
    if (startAt > 0 && !resolved.seekable && !resolved.live) {
      src += `&start=${startAt.toFixed(1)}`;
      offset = startAt;
    }
    await attach(src, resolved.hls === true);
    if (token !== loadToken) return;
    if (resolved.live) set({ duration: 0, position: 0 });
    if (startAt > 0 && resolved.seekable) {
      audio.addEventListener("loadedmetadata", () => { audio.currentTime = startAt; }, { once: true });
    }
    leveller.newSong(resolved.gainDb);
    set({ current: resolved });
    updateMediaSession();
    if (autoplay) await playAudio();
    else set({ buffering: false });
    consecutiveErrors = 0;
    prefetchNext();
    onLiveStart(item.track);
  } catch (e) {
    if (token !== loadToken) return;
    // The server not answering at all may pass; when it says what's wrong, that's that.
    if (autoplay && e instanceof ApiError && e.status === 0) lost(e.message);
    else failed(e instanceof ApiError ? e.message : "Couldn't play this song");
  }
}

/** Times the song on has been picked up again, and what had been heard of it by the last one. */
let retries = 0;
let retriedAtMs = 0;
let retryTimer: number | null = null;
const RETRY_AFTER_MS = [500, 2_000, 6_000];

/**
 * The stream stopped (the network dropped for a moment, the server restarted, or the address
 * kept for the song ran out): the song is looked up again and carries on from where it was, before
 * it's given up as [message]. One that never started gets one more try: it's probably the song.
 */
function lost(message: string) {
  const { queue, index, position } = state();
  const item = queue[index];
  if (!item || retryTimer != null) return;
  const { kbps, thorough } = usePrefs.getState();
  resolutions.delete(`${trackKey(item.track)}|${kbps}|${thorough}`);
  const allowed = listenedMs > 0 || !navigator.onLine ? RETRY_AFTER_MS.length : 1;
  if (retries >= allowed) {
    failed(message);
    return;
  }
  const from = liveStreamOf(item.track)?.live ? 0 : position;
  set({ buffering: true, error: null });
  retriedAtMs = listenedMs;
  retryTimer = window.setTimeout(() => {
    retryTimer = null;
    if (state().queue[state().index] === item) void load(state().index, true, from, true);
  }, RETRY_AFTER_MS[retries++]);
}

/**
 * Points the player at [src]: a plain file, or an HLS playlist. Playlists play through hls.js
 * wherever it works (every current browser, iPhones included), even where the browser plays HLS
 * itself: browsers' own players start a live playlist at its end, ignoring where it says to
 * start, and an Xtra channel's playlist has minutes of songs queued past where to begin (they
 * played its last half minute, then stalled). The browser's own player is the fallback.
 */
async function attach(src: string, isHls: boolean) {
  if (hls) {
    hls.destroy();
    hls = null;
  }
  if (!isHls) {
    audio.src = src;
    return;
  }
  const { default: Hls } = await import("hls.js");
  if (!Hls.isSupported()) {
    if (!audio.canPlayType("application/vnd.apple.mpegurl")) throw new ApiError(0, "This browser can't play live streams");
    audio.src = src;
    return;
  }
  const instance = new Hls({ backBufferLength: 60, maxBufferLength: 60, liveSyncDurationCount: 3 });
  let part: number | null = null;
  instance.on(Hls.Events.ERROR, (_, data) => {
    const segment = data.frag ? ` (segment ${data.frag.sn}, track part ${data.frag.cc}, from ${upstreamHost(data.frag.url)})` : "";
    const code = data.response?.code ? ` HTTP ${data.response.code}` : "";
    reportLive(`${data.fatal ? "fatal " : ""}${data.details}${code}${segment}${data.error?.message ? `: ${data.error.message}` : ""}`, data.details);
    if (!data.fatal) return;
    if (data.type === Hls.ErrorTypes.NETWORK_ERROR) instance.startLoad();
    else if (data.type === Hls.ErrorTypes.MEDIA_ERROR) recoverMedia(instance);
    else failed("The live stream stopped");
  });
  // Each track of an Xtra channel is a new part of the stream: noted, to line up with errors.
  instance.on(Hls.Events.FRAG_CHANGED, (_, data) => {
    if (data.frag.cc === part) return;
    if (part != null) reportLive(`playing track part ${data.frag.cc} (segment ${data.frag.sn}, from ${upstreamHost(data.frag.url)})`, `part${data.frag.cc}`);
    part = data.frag.cc;
  });
  instance.loadSource(src);
  instance.attachMedia(audio);
  hls = instance;
}

/**
 * After the media pipeline failed (a track whose audio the browser couldn't take, say): hls.js
 * rebuilds it, and playback carries on if it was meant to be playing. Twice in a minute is the
 * limit; then it's given up as failed.
 */
let mediaRecoveries: number[] = [];
function recoverMedia(instance: Hls) {
  const now = Date.now();
  mediaRecoveries = mediaRecoveries.filter((at) => now - at < 60_000);
  if (mediaRecoveries.length >= 2) {
    failed("The live stream stopped");
    return;
  }
  mediaRecoveries.push(now);
  // hls.js's own advice: the second time, the audio codec may be what's wrong (a track encoded
  // differently from the one before), so it's swapped before trying again.
  const swap = mediaRecoveries.length === 2;
  reportLive(`recovering from a media error${swap ? " (swapping the audio codec)" : ""}`, `recover${mediaRecoveries.length}`);
  if (swap) instance.swapAudioCodec();
  instance.recoverMediaError();
  if (state().playing) window.setTimeout(() => { if (hls === instance) audio.play().catch(() => undefined); }, 300);
}

/** The service's host behind one of the server's relayed addresses. */
function upstreamHost(url: string | undefined): string {
  try {
    const relayed = new URL(url ?? "", location.href).searchParams.get("u");
    return new URL(relayed ?? url ?? "").host || "?";
  } catch {
    return "?";
  }
}

const lastReports: Record<string, number> = {};
/**
 * Tells the server what the player ran into on a SiriusXM channel (the server can't see the
 * browser): it goes in SiriusXM's timeline, beside what SiriusXM sent. The same thing at most
 * every few seconds.
 */
function reportLive(event: string, key = event) {
  const track = state().queue[state().index]?.track;
  if (!track?.via || track.source !== "SIRIUSXM" || !track.sourceId.startsWith("channel:")) return;
  const now = Date.now();
  if (now - (lastReports[key] ?? 0) < 5_000) return;
  lastReports[key] = now;
  const [, channel] = splitTwo(track.sourceId.slice("channel:".length));
  const ahead = player.bufferedAhead().toFixed(1);
  api.playerReport(track.via, { event: `${event} [at ${Math.round(audio.currentTime)}s, ${ahead}s loaded ahead]`, channel }).catch(() => undefined);
}

// ---- Live radio: what's on, and SiriusXM's station tracks ----

let livePoll: number | null = null;
let fetchingMore = false;

function onLiveStart(track: Track) {
  if (livePoll != null) clearInterval(livePoll);
  livePoll = null;
  const live = liveStreamOf(track);
  if (!live) return;
  if (live.kind === "station-track") {
    const [stationId, trackId] = splitTwo(track.sourceId.slice("stationtrack:".length));
    api.stationProgress(track.via!, stationId, trackId, 0, true).catch(() => undefined);
    void moreFromStation();
  }
  void pollLive();
  livePoll = window.setInterval(() => void pollLive(), live.kind === "station-track" ? 30_000 : live.kind === "personal" ? 3_000 : 10_000);
}

/** The id this player tuned in to one of the person's own stations with (see load). */
let personalListener: string | null = null;
let caughtUpAt = 0;

/**
 * A player can fall behind a station (each stall while loading leaves it further behind, as the
 * station goes on): far behind, it tunes in again, to hear what's on now.
 */
function catchUp(info: PersonalNow) {
  const { playing, index } = state();
  if (!playing || audio.paused || (info.behindMs ?? 0) < MAX_BEHIND_MS || Date.now() - caughtUpAt < 60_000) return;
  caughtUpAt = Date.now();
  void load(index, true);
}

const MAX_BEHIND_MS = 25_000;

// ---- One of the person's own stations: its clock, and its DJ ----

/** The server's clock less this one's. */
let clockOffset = 0;
const spoken = new Set<string>();
let welcomed: Track | null = null;
let djTimers: number[] = [];

/** The station's time [serverMs] as heard here (its stream runs a few seconds behind). */
function heardAt(info: PersonalNow, serverMs: number) {
  return serverMs - clockOffset + info.heardDelayMs;
}

function personalHeard(track: Track, info: PersonalNow) {
  clockOffset = info.serverTime - Date.now();
  const now = info.now;
  heard(now ? { title: now.title, artist: now.artist, album: now.album, artworkUrl: now.artworkUrl, song: now.song, startMs: heardAt(info, now.startMs), durationMs: now.durationMs } : null);
  set({ personal: info });
  if (!usePrefs.getState().djVoice) return;
  if (welcomed !== track && info.welcome) {
    welcomed = track;
    say(info.welcome, Date.now() + 1200);
  }
  if (info.dj && !spoken.has(info.dj.id)) {
    spoken.add(info.dj.id);
    say(info.dj.text, heardAt(info, info.dj.atMs));
  }
}

/** Has the DJ say [text] at [at] (this clock): over the start of the song, the music dipped under. */
function say(text: string, at: number) {
  const wait = at - Date.now();
  // Too late to say over the song's start (tuned in after it): it's left unsaid.
  if (wait < -6_000) return;
  djTimers.push(window.setTimeout(() => speak(text), Math.max(0, wait)));
}

function speak(text: string) {
  const { queue, index, playing } = state();
  if (!playing || !isPersonal(queue[index]?.track) || !("speechSynthesis" in window)) return;
  const utterance = new SpeechSynthesisUtterance(text);
  const voice = djVoice();
  if (voice) utterance.voice = voice;
  utterance.rate = 1.03;
  utterance.onstart = () => {
    set({ djSaid: text });
    duckTo(0.3);
  };
  const done = () => {
    if (!window.speechSynthesis.speaking && !window.speechSynthesis.pending) duckTo(1);
  };
  utterance.onend = done;
  utterance.onerror = done;
  window.speechSynthesis.speak(utterance);
}

/** A voice for the DJ: the language of the page, a natural-sounding one where there's a choice. */
function djVoice(): SpeechSynthesisVoice | null {
  const voices = window.speechSynthesis.getVoices();
  const lang = (navigator.language || "en").slice(0, 2);
  const mine = voices.filter((v) => v.lang.startsWith(lang));
  const pool = mine.length ? mine : voices.filter((v) => v.lang.startsWith("en"));
  return pool.find((v) => /natural|neural|online/i.test(v.name)) ?? pool.find((v) => /google/i.test(v.name)) ?? pool.find((v) => v.default) ?? pool[0] ?? null;
}

/** Stops the DJ (another song, a pause, another station). */
function quiet() {
  djTimers.forEach((t) => clearTimeout(t));
  djTimers = [];
  if ("speechSynthesis" in window) window.speechSynthesis.cancel();
  duckTo(1);
}

// The music dips while the DJ talks: [duck] scales the volume, eased in and out.
let duck = 1;
let duckTimer: number | null = null;

function duckTo(target: number) {
  if (duckTimer != null) clearInterval(duckTimer);
  duckTimer = window.setInterval(() => {
    const step = 0.07;
    duck = Math.abs(target - duck) <= step ? target : duck + Math.sign(target - duck) * step;
    applyVolume();
    if (duck === target && duckTimer != null) {
      clearInterval(duckTimer);
      duckTimer = null;
    }
  }, 30);
}

/** The volume as chosen, muted or dipped under the DJ. */
function applyVolume(scale = 1) {
  const { volume, muted } = state();
  audio.volume = Math.min(1, Math.max(0, (muted ? 0 : volume) * duck * scale));
}

/** What's on now; the song before goes into the history when it changes. */
function heard(now: LiveNow | null) {
  const before = state().liveNow;
  const same = before && now && before.title === now.title && before.artist === now.artist;
  if (same) {
    set({ liveNow: { ...now, heardAt: before.heardAt } });
    return;
  }
  endLiveStretch();
  const history = before ? [before, ...state().liveHistory.filter((h) => h.title !== before.title || h.artist !== before.artist)].slice(0, 50) : state().liveHistory;
  set({ liveNow: now ? { ...now, heardAt: Date.now() } : null, liveHistory: history });
}

async function pollLive() {
  const { queue, index, playing } = state();
  const track = queue[index]?.track;
  const live = track && liveStreamOf(track);
  if (!track || !live || (!playing && state().liveNow)) return;
  try {
    if (live.kind === "channel") {
      const [type, id] = splitTwo(track.sourceId.slice("channel:".length));
      // Where the player is in the stream, as a time: what's heard, not what's newest.
      const at = hls?.playingDate?.getTime() ?? Date.now();
      const now = await api.channelNow(track.via!, type, id, at);
      if (state().queue[state().index]?.track !== track) return;
      heard(now ? { title: now.title, artist: now.artist, album: now.album, artworkUrl: now.artworkUrl, song: now.song, startMs: now.startMs, durationMs: now.durationMs } : null);
    } else if (live.kind === "personal") {
      const info = await api.personalNow(track.sourceId, timeZone(), personalListener ?? undefined, audio.currentTime * 1000);
      if (state().queue[state().index]?.track !== track) return;
      personalHeard(track, info);
      catchUp(info);
    } else if (live.kind === "radio") {
      const { title } = await api.radioNow(track.via!, track.sourceId.replace(/^hls:/, ""));
      if (state().queue[state().index]?.track !== track) return;
      heard(title ? splitRadioTitle(title) : null);
    } else if (playing) {
      const [stationId, trackId] = splitTwo(track.sourceId.slice("stationtrack:".length));
      api.stationProgress(track.via!, stationId, trackId, Math.round(audio.currentTime * 1000), false).catch(() => undefined);
    }
    updateMediaSession();
  } catch {
    // What's-on is a nicety; the music keeps playing.
  }
}

/** Near the end of a Pandora station's queue, asks SiriusXM for more of it. */
async function moreFromStation() {
  const { queue, index } = state();
  const last = queue[queue.length - 1]?.track;
  if (fetchingMore || !last || index < queue.length - 3) return;
  if (!(last.source === "SIRIUSXM" && last.sourceId.startsWith("stationtrack:") && last.via)) return;
  const [stationId] = splitTwo(last.sourceId.slice("stationtrack:".length));
  fetchingMore = true;
  try {
    const more = await api.station(last.via, { stationId, name: last.album, more: true });
    if (more.tracks.length) set({ queue: [...state().queue, ...more.tracks.map(itemOf)] });
  } catch {
    // Tried again at the next track.
  } finally {
    fetchingMore = false;
  }
}

function failed(message: string) {
  consecutiveErrors++;
  set({ error: message, buffering: false, playing: false });
  // Skip what can't be played, as the app does, but don't run through a whole queue of failures.
  const { index, queue } = state();
  if (consecutiveErrors < 4 && index + 1 < queue.length) {
    const token = loadToken;
    setTimeout(() => { if (token === loadToken) void load(index + 1, true); }, 1500);
  }
}

async function playAudio() {
  await leveller.start();
  try {
    await audio.play();
  } catch (e) {
    // A browser refusing to start without a click: wait for one.
    if (e instanceof DOMException && e.name === "NotAllowedError") set({ playing: false, buffering: false });
    else if (!(e instanceof DOMException && e.name === "AbortError")) throw e;
  }
}

function prefetchNext() {
  const { queue, index } = state();
  const next = queue[index + 1];
  // Live radio and Pandora station songs play from their own addresses: nothing to look up ahead.
  if (next && !liveStreamOf(next.track)) resolve(next.track).catch(() => undefined);
}

function nextIndex(): number | null {
  const { queue, index, repeat } = state();
  if (index + 1 < queue.length) return index + 1;
  if (repeat === "all" && queue.length) return 0;
  return null;
}

// ---- Audio events ----

audio.addEventListener("timeupdate", () => {
  const now = performance.now();
  if (!audio.paused && lastTick) listenedMs += Math.min(now - lastTick, 2000);
  lastTick = now;
  // Playing well again: the next time the stream is lost starts from the beginning.
  if (retries && listenedMs - retriedAtMs > 15_000) retries = 0;
  set({ position: offset + audio.currentTime });
  updatePositionState();
});
/** When the player started waiting for data (0: it isn't), and whether a pause is the person's. */
let stalledAt = 0;
let pausing = false;
const STALL_REPORT_MS = 8_000;

audio.addEventListener("durationchange", () => {
  if (isFinite(audio.duration) && audio.duration > 0) set({ duration: offset + audio.duration });
});
audio.addEventListener("playing", () => {
  if (stalledAt && Date.now() - stalledAt > STALL_REPORT_MS) reportLive(`playing again after ${Math.round((Date.now() - stalledAt) / 1000)}s`, "resumed");
  stalledAt = 0;
  set({ playing: true, buffering: false, error: null });
});
audio.addEventListener("pause", () => {
  lastTick = 0;
  if (!pausing && hls && !audio.ended) reportLive("the browser paused it (not the pause button)", "paused");
  pausing = false;
  if (!audio.ended) set({ playing: false });
});
audio.addEventListener("waiting", () => {
  set({ buffering: true });
  stalledAt = Date.now();
  const at = stalledAt;
  window.setTimeout(() => {
    if (stalledAt === at && state().playing) reportLive(`stalled for ${STALL_REPORT_MS / 1000}s`, "stalled");
  }, STALL_REPORT_MS);
  // A browser asks again and again for the rest of a song whose connection died, and never says
  // so: after a while it's picked up afresh. (hls.js looks after its own streams.)
  if (hls) return;
  const token = loadToken;
  window.setTimeout(() => {
    if (stalledAt === at && token === loadToken && !audio.paused) lost("The song stopped loading");
  }, listenedMs > 0 ? 12_000 : 40_000);
});
audio.addEventListener("ended", () => {
  // Live radio has no end: the station's connection was closed.
  if (state().current?.live) {
    lost("The station stopped");
    return;
  }
  reportListen();
  if (state().sleepAt === "track") {
    set({ sleepAt: null, playing: false });
    return;
  }
  if (state().repeat === "one") {
    void load(state().index, true);
    return;
  }
  const next = nextIndex();
  if (next != null) void load(next, true);
  else set({ playing: false, position: 0 });
});
audio.addEventListener("error", () => {
  if (!audio.src || state().buffering === false && !state().playing) return;
  // A live stream's media pipeline failing: rebuilt rather than given up (see recoverMedia).
  if (hls) {
    reportLive(`media error ${audio.error?.code ?? "?"}${audio.error?.message ? `: ${audio.error.message}` : ""}`, "mediaerror");
    recoverMedia(hls);
    return;
  }
  lost("The song stopped loading");
});
audio.volume = state().volume;

// The sleep timer fades out over the last 10 seconds.
setInterval(() => {
  const { sleepAt } = state();
  if (typeof sleepAt !== "number") return;
  const left = sleepAt - Date.now();
  if (left <= 0) {
    audio.pause();
    set({ sleepAt: null });
    applyVolume();
  } else if (left < 10_000) {
    applyVolume(left / 10_000);
  }
}, 250);

// ---- Media keys and the system's now-playing controls ----

function updateMediaSession() {
  if (!("mediaSession" in navigator)) return;
  const item = state().queue[state().index];
  if (!item) return;
  const base = state().current?.track ?? item.track;
  const now = state().liveNow;
  const track = now ? { ...base, title: now.title || base.title, artist: now.artist || base.title, album: base.title, artworkUrl: now.artworkUrl ?? base.artworkUrl } : base;
  const artwork = art(track.artworkUrl, 512);
  navigator.mediaSession.metadata = new MediaMetadata({
    title: track.title,
    artist: track.artist,
    album: track.album ?? "",
    artwork: artwork ? [{ src: artwork, sizes: "512x512" }] : [],
  });
  document.title = `${track.title} · ${track.artist}`;
}

function updatePositionState() {
  if (!("mediaSession" in navigator) || !navigator.mediaSession.setPositionState) return;
  const { duration, position } = state();
  if (duration > 0 && position <= duration) {
    try {
      navigator.mediaSession.setPositionState({ duration, position, playbackRate: 1 });
    } catch {
      // Some browsers are fussy about the numbers.
    }
  }
}

if ("mediaSession" in navigator) {
  const handlers: [MediaSessionAction, MediaSessionActionHandler][] = [
    ["play", () => void player.play()],
    ["pause", () => player.pause()],
    ["nexttrack", () => player.next()],
    ["previoustrack", () => player.previous()],
    ["seekto", (details) => details.seekTime != null && player.seek(details.seekTime)],
    ["seekbackward", () => player.seek(Math.max(0, state().position - 10))],
    ["seekforward", () => player.seek(state().position + 10)],
  ];
  for (const [action, handler] of handlers) {
    try {
      navigator.mediaSession.setActionHandler(action, handler);
    } catch {
      // Not every browser knows every action.
    }
  }
}

// ---- Keeping the queue across visits ----

const STORAGE_KEY = "samm.player";

function save() {
  try {
    const { queue, index, position, volume, muted, repeat } = state();
    localStorage.setItem(STORAGE_KEY, JSON.stringify({ queue: queue.slice(0, 1000), index, position, volume, muted, repeat }));
  } catch {
    // Storage full or off: the queue just won't survive a reload.
  }
}

function restore() {
  try {
    const saved = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? "null");
    if (!saved || !Array.isArray(saved.queue)) return;
    const index = Math.min(saved.index ?? -1, saved.queue.length - 1);
    set({
      queue: saved.queue,
      index,
      duration: (saved.queue[index]?.track?.durationMs ?? 0) / 1000,
      position: saved.position ?? 0,
      volume: saved.volume ?? 1,
      muted: saved.muted ?? false,
      repeat: saved.repeat ?? "off",
    });
    audio.volume = saved.muted ? 0 : saved.volume ?? 1;
  } catch {
    // Nothing usable saved.
  }
}

restore();
let saveTimer: number | null = null;
usePlayer.subscribe(() => {
  if (saveTimer == null) saveTimer = window.setTimeout(() => { saveTimer = null; save(); }, 1000);
});
window.addEventListener("beforeunload", () => {
  reportListen();
  save();
});
usePrefs.subscribe((prefs, previous) => {
  if (prefs.levelling !== previous.levelling) leveller.setEnabled(prefs.levelling);
  if (prefs.kbps !== previous.kbps || prefs.thorough !== previous.thorough) resolutions.clear();
});
leveller.setEnabled(usePrefs.getState().levelling);

// ---- What the interface calls ----

export const player = {
  /** Where a live stream is, as a time (what's heard, not what's newest); null when it can't say. */
  liveClock(): number | null {
    // A personal station's times are already on this clock, as heard.
    if (isPersonal(state().queue[state().index]?.track)) return Date.now();
    return hls?.playingDate?.getTime() ?? null;
  },

  /** Replaces the queue with [tracks] and plays from [start]. */
  /** Carries on with a queue another device was playing, from the same moment. */
  takeOver(tracks: Track[], index: number, seconds: number, playing: boolean) {
    if (!tracks.length) return;
    set({ queue: tracks.map(itemOf) });
    void load(Math.min(Math.max(index, 0), tracks.length - 1), playing, Math.max(0, seconds));
  },

  playTracks(tracks: Track[], start = 0) {
    // Songs a playlist names that weren't found are left out.
    const from = tracks[Math.min(start, tracks.length - 1)];
    const playable = tracks.filter((t) => !isMissing(t));
    if (!playable.length) return;
    set({ queue: playable.map(itemOf) });
    void load(Math.max(0, from ? playable.indexOf(from) : 0), true);
  },

  playShuffled(tracks: Track[]) {
    player.playTracks(shuffled(tracks), 0);
  },

  /** Puts [tracks] right after the playing song. */
  playNext(all: Track[]) {
    const tracks = all.filter((t) => !isMissing(t));
    if (!tracks.length) return;
    const { queue, index } = state();
    if (index < 0) return player.playTracks(tracks);
    set({ queue: [...queue.slice(0, index + 1), ...tracks.map(itemOf), ...queue.slice(index + 1)] });
    prefetchNext();
  },

  addToQueue(all: Track[]) {
    const tracks = all.filter((t) => !isMissing(t));
    if (!tracks.length) return;
    const { queue, index } = state();
    set({ queue: [...queue, ...tracks.map(itemOf)] });
    if (index < 0) void load(0, true);
  },

  jumpTo(index: number) {
    void load(index, true);
  },

  remove(index: number) {
    const { queue, index: current } = state();
    if (index === current) {
      const rest = queue.filter((_, i) => i !== index);
      set({ queue: rest });
      if (rest.length && index < rest.length) void load(index, state().playing);
      else {
        audio.pause();
        hls?.destroy();
        hls = null;
        audio.removeAttribute("src");
        set({ index: rest.length ? rest.length - 1 : -1, current: null, playing: false, liveNow: null, liveHistory: [] });
      }
      return;
    }
    set({ queue: queue.filter((_, i) => i !== index), index: index < current ? current - 1 : current });
  },

  move(from: number, to: number) {
    const { queue, index } = state();
    if (from === to || from < 0 || to < 0 || from >= queue.length || to >= queue.length) return;
    const next = [...queue];
    const [moved] = next.splice(from, 1);
    next.splice(to, 0, moved);
    let current = index;
    if (from === index) current = to;
    else if (from < index && to >= index) current--;
    else if (from > index && to <= index) current++;
    set({ queue: next, index: current });
  },

  /** Shuffles what's still to come. */
  shuffleUpcoming() {
    const { queue, index } = state();
    set({ queue: [...queue.slice(0, index + 1), ...shuffled(queue.slice(index + 1))] });
    prefetchNext();
  },

  clearUpcoming() {
    const { queue, index } = state();
    set({ queue: queue.slice(0, index + 1) });
  },

  async play() {
    const { index, queue, current, position } = state();
    if (index < 0 || !queue[index]) return;
    if (retryTimer != null) return load(index, true, position, true);
    // After a reload, or after an error: load the song (where it was) first.
    if (!current || !audio.src) return load(index, true, position);
    set({ playing: true });
    await playAudio();
  },

  pause() {
    pausing = true;
    audio.pause();
    if (retryTimer != null) {
      // Waiting to pick the song up again: playing it does that now.
      clearTimeout(retryTimer);
      retryTimer = null;
      set({ current: null, playing: false, buffering: false });
    }
    quiet();
    // One of the person's own stations: let go of it (the station stops sending, and goes off
    // the air once nobody's listening); playing again tunes in to what's on then.
    if (isPersonal(state().queue[state().index]?.track)) {
      audio.removeAttribute("src");
      audio.load();
      set({ current: null, playing: false, buffering: false });
    }
  },

  toggle() {
    if (state().playing && !audio.paused) player.pause();
    else void player.play();
  },

  next() {
    // One of the person's own stations: the station moves on to its next song.
    const track = state().queue[state().index]?.track;
    if (track && isPersonal(track)) {
      quiet();
      api.personalSkip(track.sourceId, state().personal?.songKey).then((result) => {
        // Behind the station: tuned in again, to hear the next song now.
        if (result?.retune && state().queue[state().index]?.track === track) void load(state().index, true);
        else setTimeout(() => void pollLive(), 1500);
      }, () => undefined);
      return;
    }
    const next = nextIndex();
    if (next != null) void load(next, true);
  },

  previous() {
    const { index, position } = state();
    if (position > 3 || index <= 0) player.seek(0);
    else void load(index - 1, true);
  },

  seek(seconds: number) {
    const { current, duration, playing } = state();
    if (current?.live) return;
    const to = Math.max(0, duration > 0 ? Math.min(seconds, duration - 0.5) : seconds);
    if (!current) {
      set({ position: to });
      return;
    }
    if (current.seekable) {
      audio.currentTime = to;
    } else {
      // The server starts the song again from there.
      offset = to;
      audio.src = `${current.streamUrl}&start=${to.toFixed(1)}`;
      set({ position: to, buffering: true });
      if (playing) void playAudio();
    }
  },

  setVolume(volume: number) {
    const v = Math.min(1, Math.max(0, volume));
    set({ volume: v, muted: false });
    applyVolume();
  },

  toggleMute() {
    set({ muted: !state().muted });
    applyVolume();
  },

  cycleRepeat() {
    const order: Repeat[] = ["off", "all", "one"];
    set({ repeat: order[(order.indexOf(state().repeat) + 1) % order.length] });
  },

  sleepIn(minutes: number | "track" | null) {
    applyVolume();
    set({ sleepAt: minutes == null ? null : minutes === "track" ? "track" : Date.now() + minutes * 60_000 });
  },

  /** Plays a live channel or station (replacing the queue). */
  playLive(track: Track) {
    player.playTracks([track]);
  },

  /** Starts a Pandora artist station: its first tracks, more as they're played. */
  startStation(tracks: Track[]) {
    player.playTracks(tracks);
  },

  /** Thumbs a Pandora station track up or down (down skips it, as Pandora does). */
  async thumb(direction: "UP" | "DOWN") {
    const { queue, index, thumbs, personal } = state();
    const track = queue[index]?.track;
    // One of the person's own stations: up plays it more, down never again (and moves on).
    if (track && isPersonal(track)) {
      const key = personal?.songKey;
      if (!personal || !key) return;
      const next = personal.thumb === direction ? "NONE" : direction;
      set({ personal: { ...personal, thumb: next === "NONE" ? undefined : next } });
      try {
        await api.personalThumb(track.sourceId, key, next);
        if (next === "DOWN") {
          quiet();
          setTimeout(() => void pollLive(), 1500);
        }
      } catch (e) {
        set({ personal });
        throw e;
      }
      return;
    }
    if (!track?.via || !track.sourceId.startsWith("stationtrack:")) return;
    const [stationId, trackId] = splitTwo(track.sourceId.slice("stationtrack:".length));
    const next = thumbs[trackId] === direction ? "NONE" : direction;
    const updated = { ...thumbs };
    if (next === "NONE") delete updated[trackId];
    else updated[trackId] = next;
    set({ thumbs: updated });
    try {
      await api.stationThumb(track.via, stationId, trackId, next, Math.round(audio.currentTime * 1000));
      if (next === "DOWN") player.next();
    } catch (e) {
      set({ thumbs });
      throw e;
    }
  },

  get levellingGainDb() {
    return leveller.currentGainDb;
  },

  /** Seconds loaded ahead of where it's playing. */
  bufferedAhead(): number {
    const at = audio.currentTime;
    for (let i = 0; i < audio.buffered.length; i++) {
      if (audio.buffered.start(i) <= at + 0.5 && audio.buffered.end(i) >= at) return Math.max(0, audio.buffered.end(i) - at);
    }
    return 0;
  },
};

function shuffled<T>(items: T[]): T[] {
  const copy = [...items];
  for (let i = copy.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [copy[i], copy[j]] = [copy[j], copy[i]];
  }
  return copy;
}
