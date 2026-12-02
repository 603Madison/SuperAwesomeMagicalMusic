import { ThumbsDown, ThumbsUp } from "lucide-react";
import type { Track } from "../lib/types";
import { isPersonal, splitTwo } from "../player/live";
import { player, usePlayer } from "../player/player";
import { errorToast, IconButton } from "./ui";

/**
 * Thumbs up and down (filled and in the theme's colour when given, as the favourite heart) for a Pandora station's song (down skips it, as Pandora does), or for the
 * song on one of the person's own stations (up: more like it; down: never again); nothing for
 * anything else.
 */
export function StationThumbs({ track, size = 18 }: { track: Track | undefined; size?: number }) {
  const thumbs = usePlayer((s) => s.thumbs);
  const personal = usePlayer((s) => s.personal);
  if (isPersonal(track)) {
    if (!personal?.songKey) return null;
    return (
      <>
        <IconButton label="Thumbs down (never play it again)" active={personal.thumb === "DOWN"} onClick={() => player.thumb("DOWN").catch(errorToast)}><ThumbsDown size={size} fill={personal.thumb === "DOWN" ? "currentColor" : "none"} /></IconButton>
        <IconButton label="Thumbs up (more like this)" active={personal.thumb === "UP"} onClick={() => player.thumb("UP").catch(errorToast)}><ThumbsUp size={size} fill={personal.thumb === "UP" ? "currentColor" : "none"} /></IconButton>
      </>
    );
  }
  const trackId = track?.sourceId.startsWith("stationtrack:") ? splitTwo(track.sourceId.slice("stationtrack:".length))[1] : null;
  if (!trackId) return null;
  const thumb = thumbs[trackId];
  return (
    <>
      <IconButton label="Thumbs down (skips it)" active={thumb === "DOWN"} onClick={() => player.thumb("DOWN").catch(errorToast)}><ThumbsDown size={size} fill={thumb === "DOWN" ? "currentColor" : "none"} /></IconButton>
      <IconButton label="Thumbs up" active={thumb === "UP"} onClick={() => player.thumb("UP").catch(errorToast)}><ThumbsUp size={size} fill={thumb === "UP" ? "currentColor" : "none"} /></IconButton>
    </>
  );
}
