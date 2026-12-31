//! Home, the first page: the playlists used last, your radio, and the last few songs.

use std::rc::Rc;

use adw::prelude::*;
use gtk::glib;

use crate::api::{PlaylistSummary, Track};
use crate::ui::ctx;
use crate::ui::forms::run;
use crate::ui::widgets::{button, card, card_grid, heading, mosaic, nav_page, page_box, page_title, scrolled, status, track_key, track_list};

const PLAYLISTS_SHOWN: usize = 8;
const STATIONS_SHOWN: usize = 6;
const SONGS_SHOWN: usize = 6;

fn greeting(hour: i32) -> &'static str {
    match hour {
        0..=4 => "Good night",
        5..=11 => "Good morning",
        12..=17 => "Good afternoon",
        _ => "Good evening",
    }
}

/// A heading with "See all" at its end, which opens [section].
fn heading_with_more(title: &str, section: &'static str) -> gtk::Box {
    let row = gtk::Box::builder().spacing(12).build();
    let text = heading(title);
    text.set_hexpand(true);
    row.append(&text);
    let more = button(None, "See all", "ghost");
    more.set_valign(gtk::Align::End);
    more.connect_clicked(move |_| crate::ui::window::show_section(section));
    row.append(&more);
    row
}

/// A playlist, small enough for several to show at once: its cover and its name.
fn playlist_tile(playlist: &PlaylistSummary) -> gtk::Button {
    let row = gtk::Box::builder().spacing(12).build();
    row.append(&mosaic(&playlist.artwork, 60));
    let name = gtk::Label::builder()
        .label(&playlist.name)
        .xalign(0.0)
        .wrap(true)
        .wrap_mode(gtk::pango::WrapMode::WordChar)
        .lines(2)
        .ellipsize(gtk::pango::EllipsizeMode::End)
        .max_width_chars(18)
        .hexpand(true)
        .build();
    name.add_css_class("card-title");
    row.append(&name);
    let tile = gtk::Button::builder().child(&row).tooltip_text(&playlist.name).build();
    tile.add_css_class("home-tile");
    let (id, name) = (playlist.id.clone(), playlist.name.clone());
    tile.connect_clicked(move |_| ctx().open_playlist(&id, &name));
    tile
}

pub fn home_page() -> adw::NavigationPage {
    let content = page_box();
    let who = ctx().config.borrow().user.as_ref().map(|u| u.display_name.clone()).unwrap_or_default();
    let hour = glib::DateTime::now_local().map(|d| d.hour()).unwrap_or(12);
    let hello = match who.split_whitespace().next() {
        Some(first) => format!("{}, {first}", greeting(hour)),
        None => greeting(hour).to_string(),
    };
    content.append(&page_title(&hello, ""));
    let holder = gtk::Box::builder().orientation(gtk::Orientation::Vertical).spacing(6).build();
    holder.append(&crate::ui::widgets::loading());
    content.append(&holder);
    let (page, _) = nav_page("Home", &scrolled(&content));
    let Some(api) = ctx().api() else { return page };
    run(
        async move {
            let (playlists, own, top, favourites, history) = tokio::join!(
                api.playlists(),
                api.personal_stations(),
                api.live_top(8),
                api.live_favorites(),
                api.history_before(None)
            );
            // The playlists' answer says whether the server is there; the rest may be missing.
            let mut stations: Vec<Track> = own.unwrap_or_default().into_iter().filter(|s| s.ready).map(|s| s.track).collect();
            stations.extend(top.unwrap_or_default());
            stations.extend(favourites.unwrap_or_default());
            let songs = history.unwrap_or_default().into_iter().map(|l| l.track).filter(|t| !t.is_live()).collect::<Vec<_>>();
            Ok((playlists?, first_of_each(stations, STATIONS_SHOWN), first_of_each(songs, SONGS_SHOWN)))
        },
        move |result| {
            crate::ui::forms::clear(&holder);
            match result {
                Ok((playlists, stations, songs)) => show(&holder, &playlists, &stations, songs),
                Err(e) => {
                    holder.append(&status("samm-triangle-alert-symbolic", "Couldn't load this", &e.to_string()));
                    ctx().failed(&e);
                }
            }
        },
    );
    page
}

/// The first [limit] of [tracks], each once.
fn first_of_each(tracks: Vec<Track>, limit: usize) -> Vec<Track> {
    let mut seen = std::collections::HashSet::new();
    tracks.into_iter().filter(|t| seen.insert(track_key(t))).take(limit).collect()
}

fn show(into: &gtk::Box, playlists: &[PlaylistSummary], stations: &[Track], songs: Vec<Track>) {
    if playlists.is_empty() && stations.is_empty() && songs.is_empty() {
        let empty = status(
            "samm-music-symbolic",
            "Nothing here yet",
            "Your playlists, radio stations and last songs show here once you've listened to something.",
        );
        let find = button(None, "Find something to play", "suggested");
        find.set_halign(gtk::Align::Center);
        find.connect_clicked(|_| crate::ui::window::show_section("Search"));
        empty.append(&find);
        into.append(&empty);
        return;
    }
    if !playlists.is_empty() {
        into.append(&heading_with_more("Your playlists", "Library"));
        let grid = gtk::FlowBox::builder()
            .selection_mode(gtk::SelectionMode::None)
            .homogeneous(true)
            .min_children_per_line(2)
            .max_children_per_line(4)
            .column_spacing(10)
            .row_spacing(10)
            .build();
        for playlist in playlists.iter().take(PLAYLISTS_SHOWN) {
            grid.append(&playlist_tile(playlist));
        }
        into.append(&grid);
    }
    if !stations.is_empty() {
        into.append(&heading_with_more("Your radio", "Radio"));
        let grid = card_grid();
        for station in stations {
            let s = station.clone();
            grid.append(&card(station.artwork_url.as_deref(), 132, false, &station.title, "", move || {
                crate::ui::radio::play_favourite(&s)
            }));
        }
        into.append(&grid);
    }
    if !songs.is_empty() {
        into.append(&heading("Recently played"));
        into.append(&track_list(Rc::new(songs), false));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn each_station_shows_once() {
        let track = |id: &str| Track {
            source: "RADIO".into(),
            source_id: id.into(),
            ..Default::default()
        };
        let shown = first_of_each(vec![track("mine"), track("a"), track("mine"), track("b"), track("c")], 3);
        let ids: Vec<&str> = shown.iter().map(|t| t.source_id.as_str()).collect();
        assert_eq!(ids, vec!["mine", "a", "b"]);
        assert_eq!(greeting(9), "Good morning");
        assert_eq!(greeting(23), "Good evening");
    }
}
