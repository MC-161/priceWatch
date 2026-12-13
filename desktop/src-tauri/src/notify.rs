//! Native notifications. The backend's outbox delivers each alert at least once; this side shows
//! each alert id at most once, by remembering the ids it has shown (on disk, so a restart doesn't
//! show old ones again). At least once plus deduplication is an exactly-once notification, the same
//! as ntfy's sequence id on your phone.

use std::collections::VecDeque;
use std::fs;
use std::path::PathBuf;
use std::thread;
use std::time::Duration;

use serde::Deserialize;
use tauri::{AppHandle, Manager};
use tauri_plugin_notification::NotificationExt;

use crate::backend::Backend;

#[derive(Deserialize)]
struct Notification {
    id: String,
    title: String,
    body: String,
}

const REMEMBER: usize = 500;

pub fn listen(app: AppHandle) {
    let _ = app.notification().request_permission();
    thread::spawn(move || {
        let file = shown_file(&app);
        let mut shown = load(&file);
        loop {
            let Some(endpoint) = app.state::<Backend>().endpoint() else {
                thread::sleep(Duration::from_secs(2));
                continue;
            };
            // A long poll: the backend answers as soon as there's an alert, or empty after 25s.
            let batch = endpoint
                .get("/desktop/notifications", Duration::from_secs(40))
                .ok()
                .and_then(|r| r.into_json::<Vec<Notification>>().ok());
            let Some(batch) = batch else {
                thread::sleep(Duration::from_secs(5));
                continue;
            };
            for n in batch {
                if !shown.contains(&n.id) {
                    let _ = app.notification().builder().title(&n.title).body(&n.body).show();
                    shown.push_back(n.id.clone());
                    while shown.len() > REMEMBER {
                        shown.pop_front();
                    }
                    save(&file, &shown);
                    crate::tray::refresh(&app);
                }
                // Confirm even if it was already shown: that's what lets the outbox mark it sent.
                if endpoint.post(&format!("/desktop/notifications/{}/shown", n.id), Duration::from_secs(5)).is_err() {
                    thread::sleep(Duration::from_secs(2)); // don't spin if the backend is struggling
                }
            }
        }
    });
}

fn shown_file(app: &AppHandle) -> PathBuf {
    app.path()
        .app_data_dir()
        .unwrap_or_else(|_| std::env::temp_dir())
        .join("shown-alerts.json")
}

fn load(path: &PathBuf) -> VecDeque<String> {
    fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str::<VecDeque<String>>(&s).ok())
        .unwrap_or_default()
}

fn save(path: &PathBuf, shown: &VecDeque<String>) {
    if let Ok(json) = serde_json::to_string(shown) {
        let tmp = path.with_extension("tmp");
        if fs::write(&tmp, json).is_ok() {
            let _ = fs::rename(tmp, path); // replace in one step, so a crash can't leave half a file
        }
    }
}
