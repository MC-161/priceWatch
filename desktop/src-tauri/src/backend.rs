//! The Java backend: started as a child process on a free port with a fresh secret, stopped
//! cleanly on quit so the embedded database shuts down properly.
//!
//! The backend is the whole product (scheduler, database, the pages in the window). This shell
//! only starts it, shows it and stops it.

use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom};
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use tauri::{AppHandle, Manager};

/// A backend that's up: where it listens and the secret it expects.
#[derive(Clone)]
pub struct Endpoint {
    pub port: u16,
    pub token: String,
}

impl Endpoint {
    pub fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{}", self.port, path)
    }

    pub fn get(&self, path: &str, timeout: Duration) -> Result<ureq::Response, ureq::Error> {
        ureq::get(&self.url(path))
            .timeout(timeout)
            .set("X-PriceWatch-Token", &self.token)
            .call()
    }

    pub fn post(&self, path: &str, timeout: Duration) -> Result<ureq::Response, ureq::Error> {
        ureq::post(&self.url(path))
            .timeout(timeout)
            .set("X-PriceWatch-Token", &self.token)
            .call()
    }
}

/// Shared state: the running backend, if any.
#[derive(Default)]
pub struct Backend {
    inner: Mutex<Option<(Endpoint, Child)>>,
}

impl Backend {
    pub fn endpoint(&self) -> Option<Endpoint> {
        self.inner.lock().unwrap().as_ref().map(|(e, _)| e.clone())
    }
}

pub fn log_path(app: &AppHandle) -> PathBuf {
    app.path()
        .app_log_dir()
        .unwrap_or_else(|_| std::env::temp_dir())
        .join("backend.log")
}

/// Start the backend and wait until it answers its health check. `status` reports progress to
/// the splash page.
pub fn start(app: &AppHandle, status: impl Fn(&str)) -> Result<Endpoint, String> {
    stop(app); // never two backends on one database
    let (java, jar) = locate(app)?;
    let data = app
        .path()
        .app_data_dir()
        .map_err(|e| format!("No data folder: {e}"))?;
    let db = data.join("db");
    let first_run = !db.exists();
    fs::create_dir_all(&data).map_err(|e| format!("Couldn't create {}: {e}", data.display()))?;

    let log = log_path(app);
    if let Some(dir) = log.parent() {
        let _ = fs::create_dir_all(dir);
    }
    if log.exists() {
        let _ = fs::rename(&log, log.with_extension("previous.log"));
    }
    let out = File::create(&log).map_err(|e| format!("Couldn't write the log: {e}"))?;
    let err = out.try_clone().map_err(|e| e.to_string())?;

    let port = free_port()?;
    let token = new_token()?;
    let proof = new_token()?;

    let mut cmd = Command::new(&java);
    cmd.args(["-Xmx384m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-jar"])
        .arg(&jar)
        .arg("--spring.profiles.active=desktop")
        .env("SERVER_PORT", port.to_string())
        .env("PRICEWATCH_DESKTOP_TOKEN", &token)
        .env("PRICEWATCH_READY_PROOF", &proof)
        .env("PRICEWATCH_DATA_DIR", &db)
        .env("PRICEWATCH_PARENT_PID", std::process::id().to_string())
        .env("INSTANCE_ID", "desktop")
        .stdin(Stdio::null())
        .stdout(Stdio::from(out))
        .stderr(Stdio::from(err));
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW: no console window behind the app
    }
    let mut child = cmd
        .spawn()
        .map_err(|e| format!("Couldn't start Java ({}): {e}", java.display()))?;

    let endpoint = Endpoint { port, token };
    status(if first_run { "Setting up your database for the first time" } else { "Opening your watchlist" });

    let began = Instant::now();
    loop {
        if let Ok(Some(code)) = child.try_wait() {
            return Err(format!("The backend stopped during startup ({code}).\n{}", tail(&log)));
        }
        if began.elapsed() > Duration::from_secs(120) {
            terminate(&mut child);
            return Err(format!("The backend didn't start within 2 minutes.\n{}", tail(&log)));
        }
        let healthy = ureq::get(&endpoint.url("/actuator/health"))
            .timeout(Duration::from_secs(1))
            .call()
            .ok()
            .and_then(|r| r.into_string().ok())
            .is_some_and(|body| body.contains("\"UP\""));
        if healthy {
            // Another program could have taken the port in the moment before Java did, and it would be
            // sent the token next. Only the backend just started knows this launch's proof.
            let ours = ureq::get(&endpoint.url("/desktop/ready"))
                .timeout(Duration::from_secs(2))
                .call()
                .ok()
                .and_then(|r| r.into_string().ok())
                .is_some_and(|answer| answer == proof);
            if ours {
                break;
            }
            terminate(&mut child);
            return Err(format!("Another program is using port {port}. Try again to use a different one."));
        }
        thread::sleep(Duration::from_millis(250));
    }

    app.state::<Backend>()
        .inner
        .lock()
        .unwrap()
        .replace((endpoint.clone(), child));
    Ok(endpoint)
}

/// Whether the backend has stopped on its own. Forgets it if so, so nothing more is sent to its port.
pub fn has_died(app: &AppHandle) -> bool {
    let state = app.state::<Backend>();
    let mut inner = state.inner.lock().unwrap();
    let died = matches!(inner.as_mut().map(|(_, child)| child.try_wait()), Some(Ok(Some(_))));
    if died {
        inner.take();
    }
    died
}

/// Ask the backend to shut down (it closes the database properly), then wait. Checks in flight
/// get up to 10 seconds, so allow 20 before escalating.
pub fn stop(app: &AppHandle) {
    let Some((endpoint, mut child)) = app.state::<Backend>().inner.lock().unwrap().take() else {
        return;
    };
    let _ = endpoint.post("/desktop/quit", Duration::from_secs(3));
    if !wait_for(&mut child, Duration::from_secs(20)) {
        terminate(&mut child);
    }
}

/// SIGTERM first: the JVM runs its shutdown hooks, which stop the database. Only then SIGKILL. A
/// killed JVM can leave its Postgres running; the backend stops such a leftover on the next start.
fn terminate(child: &mut Child) {
    #[cfg(unix)]
    {
        let _ = Command::new("kill").arg("-TERM").arg(child.id().to_string()).status();
        if wait_for(child, Duration::from_secs(10)) {
            return;
        }
    }
    let _ = child.kill();
    let _ = child.wait(); // reap it, so no zombie is left
}

fn wait_for(child: &mut Child, limit: Duration) -> bool {
    let began = Instant::now();
    while began.elapsed() < limit {
        if let Ok(Some(_)) = child.try_wait() {
            return true;
        }
        thread::sleep(Duration::from_millis(100));
    }
    false
}

/// The bundled runtime and jar inside the app, or in development the jar Maven built and the Java
/// on this machine.
fn locate(app: &AppHandle) -> Result<(PathBuf, PathBuf), String> {
    let java_name = if cfg!(windows) { "java.exe" } else { "java" };
    if let Ok(res) = app.path().resource_dir() {
        let dir = res.join("backend");
        let java = dir.join("runtime").join("bin").join(java_name);
        let jar = dir.join("price-watch.jar");
        if java.exists() && jar.exists() {
            return Ok((java, jar));
        }
    }
    // A packaged app always has its own backend; a missing one means a broken install, not a dev setup.
    if !cfg!(debug_assertions) {
        return Err("This copy of Price Watch is missing its backend. Please reinstall it.".into());
    }
    let jar = std::env::var("PRICEWATCH_JAR").map(PathBuf::from).unwrap_or_else(|_| {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../target/price-watch-0.1.0-SNAPSHOT.jar")
    });
    if !jar.exists() {
        return Err(format!(
            "Couldn't find the backend at {}. Build it first with ./mvnw package.",
            jar.display()
        ));
    }
    let java = std::env::var("JAVA_HOME")
        .map(|h| PathBuf::from(h).join("bin").join(java_name))
        .unwrap_or_else(|_| PathBuf::from(java_name));
    Ok((java, jar))
}

/// Where the browser extension looks for Price Watch (extension/api.js has the same list).
const USUAL_PORTS: std::ops::RangeInclusive<u16> = 47810..=47814;

/// One of the usual ports, so the browser extension can find the app, or any free one if they're
/// all taken. The app works either way; only the extension needs the usual ones. Another process
/// could take it before Java binds it; that fails the start (see the proof in start()), and Try
/// again picks a new one.
fn free_port() -> Result<u16, String> {
    if let Some(port) = USUAL_PORTS.into_iter().find(|p| TcpListener::bind(("127.0.0.1", *p)).is_ok()) {
        return Ok(port);
    }
    TcpListener::bind("127.0.0.1:0")
        .and_then(|l| l.local_addr())
        .map(|a| a.port())
        .map_err(|e| format!("No free port: {e}"))
}

/// 256 random bits from the operating system, as hex.
fn new_token() -> Result<String, String> {
    let mut bytes = [0u8; 32];
    getrandom::getrandom(&mut bytes).map_err(|e| format!("No randomness: {e}"))?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

/// The last lines of the log, for the error screen.
fn tail(path: &PathBuf) -> String {
    let Ok(mut f) = OpenOptions::new().read(true).open(path) else {
        return String::new();
    };
    let len = f.metadata().map(|m| m.len()).unwrap_or(0);
    let _ = f.seek(SeekFrom::Start(len.saturating_sub(1500)));
    let mut s = String::new();
    let _ = f.read_to_string(&mut s);
    s.lines().rev().take(8).collect::<Vec<_>>().into_iter().rev().collect::<Vec<_>>().join("\n")
}
