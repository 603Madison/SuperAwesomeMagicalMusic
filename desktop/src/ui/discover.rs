//! Discover: playlists the server makes, from what you love, and every decade's and year's top hits.

use std::rc::Rc;

use adw::prelude::*;
use gtk::{gdk, glib};

use crate::api::{CuratedPlaylist, CuratedSection, CuratedSummary, Track};
use crate::rt::bg;
use crate::ui::ctx;
use crate::ui::widgets::{CARD_ART, button, card_grid, card_with, heading, mosaic, nav_page, page_box, page_title, play_buttons, scrolled, status, track_list};
use crate::ui::window::load_into;

/// Its songs' covers, or for a year or a decade, that large on its colours.
pub fn curated_cover(playlist: &CuratedSummary, size: i32) -> gtk::Widget {
    if playlist.badge.is_none() && !playlist.artwork.is_empty() {
        return mosaic(&playlist.artwork, size);
    }
    let colour = |i: usize, or: &str| {
        let named = playlist.colors.get(i).or(playlist.colors.first());
        named.and_then(|c| gdk::RGBA::parse(c.as_str()).ok()).unwrap_or_else(|| gdk::RGBA::parse(or).expect("a colour"))
    };
    let (from, to) = (colour(0, "#5b3fd1"), colour(1, "#0f9d77"));
    let area = gtk::DrawingArea::builder().content_width(size).content_height(size).build();
    area.set_draw_func(move |_, cr, w, h| {
        let gradient = gtk::cairo::LinearGradient::new(0.0, 0.0, w as f64, h as f64);
        for (at, c) in [(0.0, from), (1.0, to)] {
            gradient.add_color_stop_rgb(at, c.red() as f64, c.green() as f64, c.blue() as f64);
        }
        if cr.set_source(&gradient).is_ok() {
            let _ = cr.paint();
        }
    });
    let cover = gtk::Overlay::builder()
        .child(&area)
        .width_request(size)
        .height_request(size)
        .halign(gtk::Align::Center)
        .valign(gtk::Align::Center)
        .overflow(gtk::Overflow::Hidden)
        .build();
    cover.add_css_class("artwork");
    match &playlist.badge {
        Some(badge) => {
            let label = gtk::Label::new(None);
            // As big as the cover allows ("2014" is wider than "80s").
            let px = f64::from(size) * if badge.len() > 4 { 0.27 } else { 0.32 };
            label.set_markup(&format!(
                "<span foreground=\"white\" weight=\"bold\" size=\"{}\">{}</span>",
                (px * 0.75 * f64::from(gtk::pango::SCALE)) as i32,
                glib::markup_escape_text(badge)
            ));
            cover.add_overlay(&label);
        }
        None => {
            let icon = gtk::Image::builder().icon_name("samm-sparkles-symbolic").pixel_size(size / 3).build();
            icon.add_css_class("on-colour");
            cover.add_overlay(&icon);
        }
    }
    cover.upcast()
}

/// A card that opens it.
pub fn curated_card(playlist: &CuratedSummary) -> gtk::Button {
    let line = match (playlist.kind.as_str(), playlist.count) {
        ("personal", _) => "Made for you".to_string(),
        (_, count) => format!("{} songs", count.unwrap_or(0)),
    };
    let (id, name) = (playlist.id.clone(), playlist.name.clone());
    let card = card_with(&curated_cover(playlist, CARD_ART), false, &playlist.name, &line, move || ctx().open_curated(&id, &name));
    card.set_tooltip_text(Some(&playlist.description));
    card
}

pub fn discover_page() -> adw::NavigationPage {
    let content = page_box();
    content.append(&page_title("Discover", "Made from what you love, and the biggest songs of every year."));
    let holder = gtk::Box::builder().orientation(gtk::Orientation::Vertical).build();
    content.append(&holder);
    let (page, _) = nav_page("Discover", &scrolled(&content));
    load_sections(&holder, 0);
    page
}

/// Shows the sections; while some lists are still being picked, looks again a few times.
fn load_sections(holder: &gtk::Box, asked: u32) {
    let Some(api) = ctx().api() else { return };
    let holder = holder.downgrade();
    if asked == 0
        && let Some(holder) = holder.upgrade()
    {
        holder.append(&crate::ui::widgets::loading());
    }
    glib::spawn_future_local(async move {
        let found = bg(async move { api.discover().await }).await;
        let Some(into) = holder.upgrade() else { return };
        match found {
            Ok(sections) => {
                crate::ui::forms::clear(&into);
                show_sections(&into, &sections);
                let picking = sections.iter().any(|s| s.playlists.iter().any(|p| p.count.is_none()));
                if picking && asked < 8 {
                    let again = into.downgrade();
                    drop(into);
                    glib::timeout_future_seconds(4).await;
                    if let Some(again) = again.upgrade() {
                        load_sections(&again, asked + 1);
                    }
                }
            }
            Err(e) if asked == 0 => {
                crate::ui::forms::clear(&into);
                into.append(&status("samm-triangle-alert-symbolic", "Couldn't load this", &e.to_string()));
                ctx().failed(&e);
            }
            Err(_) => {}
        }
    });
}

fn show_sections(into: &gtk::Box, sections: &[CuratedSection]) {
    if !sections.iter().any(|s| s.playlists.iter().any(|p| p.kind == "personal")) {
        into.append(&status(
            "samm-compass-symbolic",
            "Yours are on the way",
            "Listen to some music, and playlists made for you show up here.",
        ));
    }
    for section in sections {
        into.append(&heading(&section.title));
        let grid = card_grid();
        for playlist in &section.playlists {
            grid.append(&curated_card(playlist));
        }
        into.append(&grid);
    }
}

pub fn curated_page(id: String, name: String) -> adw::NavigationPage {
    let content = page_box();
    let (page, _) = nav_page(&name, &scrolled(&content));
    let Some(api) = ctx().api() else { return page };
    load_into(&content, async move { bg(async move { api.curated(&id).await }).await }, show_curated);
    page
}

fn show_curated(into: &gtk::Box, playlist: CuratedPlaylist) {
    let summary = playlist.summary;
    let tracks: Rc<Vec<Track>> = Rc::new(playlist.tracks);
    let buttons = play_buttons(tracks.clone());
    let save = button(Some("samm-plus-symbolic"), "Save to my playlists", "tonal");
    save.set_sensitive(!tracks.is_empty());
    let (name, songs) = (summary.name.clone(), tracks.clone());
    save.connect_clicked(move |b| {
        let Some(api) = ctx().api() else { return };
        b.set_sensitive(false);
        let (b, name, songs) = (b.clone(), name.clone(), songs.to_vec());
        glib::spawn_future_local(async move {
            let made = name.clone();
            match bg(async move { api.create_playlist(&made, &songs).await }).await {
                Ok(_) => {
                    ctx().toast(&format!("Saved “{name}” to your playlists"));
                    crate::ui::window::refresh_sidebar();
                }
                Err(e) => {
                    b.set_sensitive(true);
                    ctx().failed(&e);
                }
            }
        });
    });
    buttons.append(&save);
    let kind = match summary.kind.as_str() {
        "personal" => "Made for you",
        _ => "Top hits",
    };
    let line = format!("{}\n{} songs", summary.description, tracks.len());
    into.append(&crate::ui::pages::hero(curated_cover(&summary, 200), kind, &summary.name, &line, &buttons));
    if tracks.is_empty() {
        into.append(&status("samm-compass-symbolic", "Nothing to put here yet", "It fills up as you listen to more music."));
        return;
    }
    into.append(&track_list(tracks, true));
}
