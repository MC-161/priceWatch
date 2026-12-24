//! Price Watch desktop: a window, a tray icon and notifications around the same backend that runs
//! as a server. The window shows the backend's own pages, so the desktop app and the web app are
//! one UI.

mod backend;
mod notify;
mod tray;

use std::sync::atomic::{AtomicBool, AtomicU16, Ordering};
use std::thread;

use tauri::{AppHandle, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_opener::OpenerExt;
use tauri_plugin_window_state::{StateFlags, WindowExt};

use backend::Backend;

/// Background loops (tray refresh, notifications) start once, on the first successful start.
static LOOPS_STARTED: AtomicBool = AtomicBool::new(false);
/// A start is under way: a second "Try again" click is ignored instead of starting a second backend.
static BOOTING: AtomicBool = AtomicBool::new(false);
/// The backend's port. Only this port on 127.0.0.1 is Price Watch: cookies aren't scoped by port,
/// so another local service must not be shown in the window (it would get the session cookie).
static BACKEND_PORT: AtomicU16 = AtomicU16::new(0);

pub fn show_window(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

/// Delete the pages, styles and scripts the window saved last time, before it opens. Versions up to
/// 0.3.0 let it reuse them without asking, so an update could show new pages with old styles. They
/// come from this computer, so fetching them again costs nothing. Settings are kept elsewhere.
fn forget_saved_pages(app: &AppHandle) {
    #[cfg(target_os = "macos")]
    if let Ok(cache) = app.path().app_cache_dir() {
        let _ = std::fs::remove_dir_all(cache.join("WebKit").join("NetworkCache"));
    }
    #[cfg(not(target_os = "macos"))]
    let _ = app;
}

/// Start the backend off the main thread, keep the splash page informed, then show the watchlist.
fn boot(app: AppHandle) {
    if BOOTING.swap(true, Ordering::SeqCst) {
        return;
    }
    thread::spawn(move || {
        let _done = Finally(|| BOOTING.store(false, Ordering::SeqCst));
        let Some(window) = app.get_webview_window("main") else { return };
        let status = |text: &str| {
            let _ = window.eval(&format!("window.pwStatus && window.pwStatus({})", js_string(text)));
        };
        match backend::start(&app, status) {
            Ok(endpoint) => {
                BACKEND_PORT.store(endpoint.port, Ordering::SeqCst);
                // One visit to /desktop/session sets the token as an HttpOnly cookie for this
                // window only; the page never sees the token itself.
                let url = endpoint.url(&format!("/desktop/session?token={}", endpoint.token));
                if let Ok(url) = url.parse() {
                    let _ = window.navigate(url);
                }
                if !LOOPS_STARTED.swap(true, Ordering::SeqCst) {
                    tray::keep_fresh(app.clone());
                    notify::listen(app.clone());
                } else {
                    tray::refresh(&app);
                }
            }
            Err(reason) => {
                tray::start_failed(&app);
                let (first, rest) = reason.split_once('\n').unwrap_or((reason.as_str(), ""));
                let _ = window.eval(&format!(
                    "window.pwFailed && window.pwFailed({}, {})",
                    js_string(first),
                    js_string(&format!("{rest}\nLog: {}", backend::log_path(&app).display()))
                ));
            }
        }
    });
}

/// Runs its closure when dropped, so the boot flag is cleared however the thread ends.
struct Finally<F: FnMut()>(F);

impl<F: FnMut()> Drop for Finally<F> {
    fn drop(&mut self) {
        (self.0)();
    }
}

/// A Rust string as a JavaScript string literal.
fn js_string(s: &str) -> String {
    serde_json::to_string(s).unwrap_or_else(|_| "\"\"".into())
}

#[tauri::command]
fn retry_start(app: AppHandle) {
    boot(app); // start() stops any backend that's still there first
}

#[tauri::command]
fn open_log_folder(app: AppHandle) {
    let _ = app.opener().reveal_item_in_dir(backend::log_path(&app));
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        // Opening the app again focuses the running one instead of starting a second backend.
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_window(app)))
        .plugin(tauri_plugin_window_state::Builder::default().build())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, None))
        .manage(Backend::default())
        .invoke_handler(tauri::generate_handler![retry_start, open_log_folder])
        .setup(|app| {
            forget_saved_pages(app.handle());
            let handle = app.handle().clone();
            let mut builder = WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
                .title("Price Watch")
                .inner_size(1280.0, 860.0)
                .min_inner_size(400.0, 560.0)
                // Lets the pages adapt to the desktop app (they check for this flag).
                .initialization_script("window.__PRICEWATCH_DESKTOP__ = true;")
                // The window shows only Price Watch. Any other address, such as a shop page, opens in
                // your browser instead of inside the app.
                .on_navigation(move |url| {
                    let internal = url.scheme() == "tauri"
                        || url.host_str() == Some("tauri.localhost")
                        || (url.host_str() == Some("127.0.0.1")
                            && url.port() == Some(BACKEND_PORT.load(Ordering::SeqCst)));
                    if !internal && (url.scheme() == "http" || url.scheme() == "https") {
                        let _ = handle.opener().open_url(url.as_str(), None::<&str>);
                    }
                    internal
                });
            #[cfg(target_os = "macos")]
            {
                builder = builder.title_bar_style(tauri::TitleBarStyle::Transparent).hidden_title(true);
            }
            let window = builder.build()?;
            let _ = window.restore_state(StateFlags::SIZE | StateFlags::POSITION | StateFlags::MAXIMIZED);

            tray::create(app.handle())?;
            boot(app.handle().clone());
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing the window hides it: checks carry on in the background, and the tray brings it back.
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .build(tauri::generate_context!())
        .expect("error while building Price Watch")
        .run(|app, event| match event {
            #[cfg(target_os = "macos")]
            RunEvent::Reopen { .. } => show_window(app),
            RunEvent::Exit => backend::stop(app),
            _ => {}
        });
}
