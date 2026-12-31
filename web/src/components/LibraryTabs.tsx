import { NavLink } from "react-router-dom";

/** Along the top of the Library's pages. */
export function LibraryTabs() {
  return (
    <nav className="tabs library-tabs" aria-label="Library">
      <NavLink to="/playlists" end>Playlists</NavLink>
      <NavLink to="/history">History</NavLink>
      <NavLink to="/wrapped">Wrapped</NavLink>
    </nav>
  );
}
