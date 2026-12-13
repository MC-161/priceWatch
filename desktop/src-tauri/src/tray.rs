//! The menu-bar (or system tray) icon: how many products are at your price, and the few things you
//! want without opening the window. Closing the window keeps Price Watch checking in the background.

use std::thread;
use std::time::{Duration, Instant};

use serde::Deserialize;
use tauri::menu::{CheckMenuItem, Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::TrayIconBuilder;
use tauri::{AppHandle, Manager, Wry};
use tauri_plugin_autostart::ManagerExt;
use tauri_plugin_notification::NotificationExt;

use crate::backend::Backend;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Summary {
    total: u32,
    at_your_price: u32,
    needs_a_look: u32,
    paused: bool,
}

/// Menu items whose text changes.
pub struct TrayItems {
    status: MenuItem<Wry>,
    pause: MenuItem<Wry>,
}

pub fn create(app: &AppHandle) -> tauri::Result<()> {
    let status = MenuItem::with_id(app, "status", "Starting", false, None::<&str>)?;
    let open = MenuItem::with_id(app, "open", "Open Price Watch", true, None::<&str>)?;
    let pause = MenuItem::with_id(app, "pause", "Pause checks", false, None::<&str>)?;
    let login = CheckMenuItem::with_id(
        app,
        "login",
        "Open at login",
        true,
        app.autolaunch().is_enabled().unwrap_or(false),
        None::<&str>,
    )?;
    let quit = MenuItem::with_id(app, "quit", "Quit Price Watch", true, Some("CmdOrCtrl+Q"))?;
    let menu = Menu::with_items(
        app,
        &[
            &status,
            &PredefinedMenuItem::separator(app)?,
            &open,
            &pause,
            &login,
            &PredefinedMenuItem::separator(app)?,
            &quit,
        ],
    )?;

    TrayIconBuilder::with_id("main")
        // A template image: macOS tints it to match the menu bar, light or dark.
        .icon_templated(tauri::image::Image::from_bytes(include_bytes!("../icons/tray.png"))?)
        .tooltip("Price Watch")
        .menu(&menu)
        .show_menu_on_left_click(true)
        .on_menu_event(move |app, event| match event.id().as_ref() {
            "open" => {
                crate::show_window(app);
                if app.state::<Backend>().endpoint().is_none() {
                    crate::boot(app.clone()); // does nothing if it's already starting
                }
            }
            "pause" => toggle_pause(app),
            "login" => {
                let auto = app.autolaunch();
                let _ = if auto.is_enabled().unwrap_or(false) { auto.disable() } else { auto.enable() };
            }
            "quit" => app.exit(0),
            _ => {}
        })
        .build(app)?;

    app.manage(TrayItems { status, pause });
    Ok(())
}

/// A second crash this soon after a restart means restarting doesn't help.
const CRASH_LOOP: Duration = Duration::from_secs(600);

/// Refresh the tray from the backend every 20 seconds, and notice if the backend has stopped:
/// without this the menu kept its last text, and checks ended with nobody told.
pub fn keep_fresh(app: AppHandle) {
    thread::spawn(move || {
        let mut restarted: Option<Instant> = None;
        loop {
            if crate::backend::has_died(&app) {
                if restarted.is_some_and(|at| at.elapsed() < CRASH_LOOP) {
                    say(&app, "Stopped: prices aren't being checked");
                    let _ = app
                        .notification()
                        .builder()
                        .title("Price Watch has stopped")
                        .body("Prices aren't being checked. Choose Open Price Watch in the menu bar to start it again.")
                        .show();
                } else {
                    say(&app, "Stopped, starting again");
                    restarted = Some(Instant::now());
                    crate::boot(app.clone());
                }
            } else {
                refresh(&app);
            }
            thread::sleep(Duration::from_secs(20));
        }
    });
}

/// Starting (or restarting) failed: the window may be hidden, so the menu has to say so too.
pub fn start_failed(app: &AppHandle) {
    say(app, "Couldn't start: prices aren't being checked");
}

fn say(app: &AppHandle, text: &str) {
    let _ = app.state::<TrayItems>().status.set_text(text);
}

pub fn refresh(app: &AppHandle) {
    let Some(endpoint) = app.state::<Backend>().endpoint() else { return };
    let Ok(summary) = endpoint
        .get("/desktop/summary", Duration::from_secs(5))
        .map_err(|_| ())
        .and_then(|r| r.into_json::<Summary>().map_err(|_| ()))
    else {
        say(app, "Not answering, trying again");
        return;
    };
    let items = app.state::<TrayItems>();
    let text = match (summary.total, summary.at_your_price, summary.paused) {
        (0, _, _) => "Nothing watched yet".to_string(),
        (n, _, true) => format!("{n} watched, checks paused"),
        (n, 0, false) => format!("{n} watched, none at your price yet"),
        (n, a, false) => format!("{a} at your price, {n} watched"),
    };
    let text = if summary.needs_a_look > 0 {
        format!("{text}, {} need a look", summary.needs_a_look)
    } else {
        text
    };
    let _ = items.status.set_text(text);
    let _ = items.pause.set_text(if summary.paused { "Resume checks" } else { "Pause checks" });
    let _ = items.pause.set_enabled(true);
    if let Some(tray) = app.tray_by_id("main") {
        // macOS shows this next to the icon: the one number worth a glance.
        let count = (summary.at_your_price > 0).then(|| summary.at_your_price.to_string());
        let _ = tray.set_title(count.as_deref());
    }
}

fn toggle_pause(app: &AppHandle) {
    let app = app.clone();
    thread::spawn(move || {
        let Some(endpoint) = app.state::<Backend>().endpoint() else { return };
        let paused = endpoint
            .get("/desktop/summary", Duration::from_secs(5))
            .ok()
            .and_then(|r| r.into_json::<Summary>().ok())
            .map(|s| s.paused)
            .unwrap_or(false);
        let path = if paused { "/system/resume" } else { "/system/pause" };
        let _ = endpoint.post(path, Duration::from_secs(5));
        refresh(&app);
    });
}
