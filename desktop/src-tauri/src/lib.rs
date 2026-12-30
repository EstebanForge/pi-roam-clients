mod config;

use config::{
    build_server_url, is_loopback_url, is_sign_in_path, normalize_server_url, origin_of,
    path_with_query_fragment, rewrite_on_origin, split_host_port, Config, DEFAULT_LOCAL_PORT,
};
use serde::{Deserialize, Serialize};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use tauri::menu::{Menu, MenuBuilder, MenuItemBuilder, SubmenuBuilder};
use tauri::webview::{NewWindowResponse, WebviewWindowBuilder};
use tauri::{AppHandle, Emitter, Manager, WebviewUrl};
use tauri_plugin_opener::OpenerExt;
use tauri_plugin_shell::process::{CommandChild, CommandEvent};
use tauri_plugin_shell::ShellExt;
use url::Url;

#[derive(Debug, Clone, Serialize, Default)]
pub struct Tunnel {
    pub state: String,
    pub auth_url: Option<String>,
    pub proxy_url: Option<String>,
    pub error: Option<String>,
    #[serde(skip_serializing)]
    pub pending_path: Option<String>,
    #[serde(skip_serializing)]
    pub remote_shown: bool,
}

pub struct AppState {
    pub config: Mutex<Config>,
    pub config_path: PathBuf,
    pub state_dir: PathBuf,
    pub local_origin: Mutex<String>,
    pub tunnel: Mutex<Tunnel>,
    pub child: Mutex<Option<CommandChild>>,
    pub generation: AtomicU64,
}

#[derive(Serialize)]
pub struct ConfigView {
    pub host: String,
    pub port: u16,
    pub server_url: String,
    pub use_embedded_tailnet: bool,
    pub local_port: u16,
    pub device_name: String,
}

#[derive(Serialize)]
pub struct StateDto {
    pub configured: bool,
    pub config: ConfigView,
    pub tunnel: Tunnel,
    pub config_path: String,
    pub state_dir: String,
}

fn state_dto(state: &AppState) -> StateDto {
    let cfg = state.config.lock().unwrap().clone();
    let tunnel = state.tunnel.lock().unwrap().clone();
    let (host, port) = split_host_port(&cfg.server_url);
    StateDto {
        configured: cfg.is_configured(),
        config: ConfigView {
            host,
            port,
            server_url: cfg.server_url,
            use_embedded_tailnet: cfg.use_embedded_tailnet,
            local_port: cfg.local_port,
            device_name: cfg.device_name,
        },
        tunnel,
        config_path: state.config_path.to_string_lossy().into_owned(),
        state_dir: state.state_dir.to_string_lossy().into_owned(),
    }
}

fn emit_state(app: &AppHandle) {
    let state = app.state::<AppState>();
    let tunnel = state.tunnel.lock().unwrap().clone();
    let _ = app.emit("tunnel-state", tunnel);
}

fn local_origin_of(url: &Url) -> String {
    if url.scheme() == "tauri" {
        format!("tauri://{}", url.host_str().unwrap_or("localhost"))
    } else {
        origin_of(url.as_str()).unwrap_or_else(|| "http://tauri.localhost".to_string())
    }
}

fn is_local_url(url: &Url, local_origin: &str) -> bool {
    if url.scheme() == "tauri" {
        return true;
    }
    if url.host_str() == Some("tauri.localhost") {
        return true;
    }
    origin_of(url.as_str()).as_deref() == Some(local_origin)
}

fn open_external_url(app: &AppHandle, raw: &str) {
    let Ok(u) = Url::parse(raw) else { return };
    match u.scheme() {
        "http" | "https" | "mailto" => {
            if let Err(e) = app.opener().open_url(raw.to_string(), None::<&str>) {
                eprintln!("[pi-roam] open external {raw}: {e}");
            }
        }
        _ => {}
    }
}

// WebKit drops mailto links before the navigation hook, so the page opens them
// through this token-guarded loopback endpoint instead.
fn start_open_bridge(app: AppHandle) -> Result<String, std::io::Error> {
    use std::io::{Read, Write};
    let listener = std::net::TcpListener::bind("127.0.0.1:0")?;
    let port = listener.local_addr()?.port();
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let token = format!("{:x}{:x}", std::process::id(), nanos);
    let endpoint = format!("http://127.0.0.1:{port}/open/{token}");
    std::thread::spawn(move || {
        for stream in listener.incoming().flatten() {
            let app = app.clone();
            let token = token.clone();
            std::thread::spawn(move || {
                let mut stream = stream;
                let _ = stream.set_read_timeout(Some(std::time::Duration::from_secs(2)));
                let mut buf = [0u8; 8192];
                let n = stream.read(&mut buf).unwrap_or(0);
                let req = String::from_utf8_lossy(&buf[..n]);
                let first = req.lines().next().unwrap_or("");
                let mut parts = first.split_whitespace();
                let method = parts.next().unwrap_or("");
                let target = parts.next().unwrap_or("");
                let status = if method == "OPTIONS" {
                    "204 No Content"
                } else {
                    let path = target.split('?').next().unwrap_or("");
                    let expected = format!("/open/{token}");
                    let url = target.split('?').nth(1).and_then(|q| {
                        q.split('&').find_map(|kv| {
                            let (k, v) = kv.split_once('=')?;
                            (k == "url").then(|| percent_decode(v))
                        })
                    });
                    let allowed = url
                        .as_deref()
                        .and_then(|u| Url::parse(u).ok())
                        .map(|u| matches!(u.scheme(), "http" | "https" | "mailto"))
                        .unwrap_or(false);
                    if method == "GET" && path == expected && allowed {
                        open_external_url(&app, url.as_deref().unwrap_or(""));
                        "204 No Content"
                    } else if method == "GET" && path == expected {
                        "400 Bad Request"
                    } else {
                        "404 Not Found"
                    }
                };
                let resp = format!(
                    "HTTP/1.1 {status}\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, OPTIONS\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                );
                let _ = stream.write_all(resp.as_bytes());
            });
        }
    });
    Ok(endpoint)
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                match u8::from_str_radix(hex, 16) {
                    Ok(b) => {
                        out.push(b);
                        i += 3;
                    }
                    Err(_) => {
                        out.push(bytes[i]);
                        i += 1;
                    }
                }
            }
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn main_guard(app: &AppHandle, url: &Url) -> bool {
    let state = app.state::<AppState>();
    let local = state.local_origin.lock().unwrap().clone();
    if is_local_url(url, &local) {
        return true;
    }
    if matches!(url.scheme(), "about" | "blob" | "data") {
        return true;
    }
    let (embedded, proxy_origin, server_origin) = {
        let cfg = state.config.lock().unwrap().clone();
        let tunnel = state.tunnel.lock().unwrap().clone();
        (
            cfg.use_embedded_tailnet,
            tunnel.proxy_url.as_deref().and_then(origin_of),
            origin_of(&cfg.server_url),
        )
    };
    let target_origin = origin_of(url.as_str());
    if embedded {
        if let (Some(t), Some(p)) = (&target_origin, &proxy_origin) {
            if t == p {
                return true;
            }
        }
        if let (Some(t), Some(s), Some(p)) = (&target_origin, &server_origin, &proxy_origin) {
            if t == s {
                if let Some(rewritten) = rewrite_on_origin(url, &p) {
                    let app2 = app.clone();
                    tauri::async_runtime::spawn(async move {
                        if let Some(w) = app2.get_webview_window("main") {
                            if let Ok(u) = Url::parse(&rewritten) {
                                let _ = w.navigate(u);
                            }
                        }
                    });
                }
                return false;
            }
        }
    } else if let (Some(t), Some(s)) = (&target_origin, &server_origin) {
        if t == s {
            return true;
        }
    }
    open_external_url(app, url.as_str());
    false
}

fn settings_guard(app: &AppHandle, url: &Url) -> bool {
    let state = app.state::<AppState>();
    let local = state.local_origin.lock().unwrap().clone();
    if is_local_url(url, &local) || matches!(url.scheme(), "about" | "blob" | "data") {
        return true;
    }
    open_external_url(app, url.as_str());
    false
}

fn stop_sidecar(state: &AppState) {
    if let Some(child) = state.child.lock().unwrap().take() {
        let _ = child.kill();
    }
}

fn show_main_local(app: &AppHandle, view: &str) {
    let state = app.state::<AppState>();
    let local = state.local_origin.lock().unwrap().clone();
    let url_str = format!("{}/index.html?view={}", local.trim_end_matches('/'), view);
    let Ok(url) = Url::parse(&url_str) else { return };
    {
        let mut t = state.tunnel.lock().unwrap();
        t.remote_shown = false;
    }
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.navigate(url);
    }
}

fn navigate_main_to_app(app: &AppHandle) {
    let state = app.state::<AppState>();
    let (base, pending) = {
        let mut t = state.tunnel.lock().unwrap();
        (t.proxy_url.clone(), t.pending_path.take())
    };
    let Some(base) = base else { return };
    let url_str = match pending {
        Some(p) if p.starts_with('/') => format!("{}{}", base.trim_end_matches('/'), p),
        _ => format!("{}/", base.trim_end_matches('/')),
    };
    let Ok(url) = Url::parse(&url_str) else { return };
    if let Some(w) = app.get_webview_window("main") {
        if w.navigate(url).is_ok() {
            state.tunnel.lock().unwrap().remote_shown = true;
        }
    }
}

fn apply(app: &AppHandle) {
    let state = app.state::<AppState>();
    let config = state.config.lock().unwrap().clone();
    let gen = state.generation.fetch_add(1, Ordering::SeqCst) + 1;
    stop_sidecar(&state);
    {
        let mut t = state.tunnel.lock().unwrap();
        t.auth_url = None;
        t.proxy_url = None;
        t.error = None;
        t.remote_shown = false;
        if !config.is_configured() {
            t.state = "NotStarted".into();
        } else if !config.use_embedded_tailnet {
            t.state = "Direct".into();
            t.proxy_url = Some(config.server_url.clone());
        } else {
            t.state = "Starting".into();
        }
    }
    emit_state(app);
    if !config.is_configured() {
        show_main_local(app, "setup");
        return;
    }
    if !config.use_embedded_tailnet {
        navigate_main_to_app(app);
        return;
    }
    show_main_local(app, "status");
    if let Err(e) = spawn_sidecar(app, &config, gen) {
        {
            let mut t = state.tunnel.lock().unwrap();
            t.state = "Error".into();
            t.error = Some(e);
        }
        emit_state(app);
    }
}

fn spawn_sidecar(app: &AppHandle, config: &Config, gen: u64) -> Result<(), String> {
    let state = app.state::<AppState>();
    let args = vec![
        "--state-dir".to_string(),
        state.state_dir.to_string_lossy().into_owned(),
        "--upstream".to_string(),
        config.server_url.clone(),
        "--port".to_string(),
        config.local_port.to_string(),
        "--hostname".to_string(),
        config.device_name.clone(),
        "--exit-on-stdin-close".to_string(),
    ];
    let cmd = app
        .shell()
        .sidecar("piroam-tsnet")
        .map_err(|e| format!("Cannot find tunnel helper: {e}"))?
        .args(args);
    let (mut rx, child) = cmd
        .spawn()
        .map_err(|e| format!("Cannot start tunnel helper: {e}"))?;
    *state.child.lock().unwrap() = Some(child);
    let app = app.clone();
    tauri::async_runtime::spawn(async move {
        while let Some(ev) = rx.recv().await {
            match ev {
                CommandEvent::Stdout(line) => {
                    let text = String::from_utf8_lossy(&line);
                    handle_sidecar_line(&app, gen, text.trim());
                }
                CommandEvent::Stderr(line) => {
                    eprintln!("[piroam-tsnet] {}", String::from_utf8_lossy(&line).trim_end());
                }
                CommandEvent::Error(e) => eprintln!("[piroam-tsnet] error: {e}"),
                CommandEvent::Terminated(p) => handle_sidecar_exit(&app, gen, p.code),
                _ => {}
            }
        }
    });
    Ok(())
}

#[derive(Deserialize)]
struct SidecarEvent {
    event: String,
    url: Option<String>,
    state: Option<String>,
    #[serde(rename = "authUrl")]
    auth_url: Option<String>,
    message: Option<String>,
}

fn handle_sidecar_line(app: &AppHandle, gen: u64, line: &str) {
    if line.is_empty() {
        return;
    }
    let Ok(ev) = serde_json::from_str::<SidecarEvent>(line) else {
        return;
    };
    let state = app.state::<AppState>();
    if state.generation.load(Ordering::SeqCst) != gen {
        return;
    }
    match ev.event.as_str() {
        "proxy" => {
            state.tunnel.lock().unwrap().proxy_url = ev.url;
            emit_state(app);
        }
        "state" => {
            let st = ev.state.unwrap_or_default();
            let (go_remote, go_local) = {
                let mut t = state.tunnel.lock().unwrap();
                t.state = st.clone();
                t.auth_url = ev.auth_url;
                t.error = None;
                if st == "Running" {
                    (!t.remote_shown && t.proxy_url.is_some(), false)
                } else {
                    (false, t.remote_shown)
                }
            };
            emit_state(app);
            if go_local {
                show_main_local(app, "status");
            }
            if go_remote {
                navigate_main_to_app(app);
            }
        }
        "error" => {
            {
                let mut t = state.tunnel.lock().unwrap();
                t.state = "Error".into();
                t.error = ev
                    .message
                    .or_else(|| Some("Tunnel helper failed".to_string()));
            }
            emit_state(app);
            show_main_local(app, "status");
        }
        _ => {}
    }
}

fn handle_sidecar_exit(app: &AppHandle, gen: u64, code: Option<i32>) {
    let state = app.state::<AppState>();
    if state.generation.load(Ordering::SeqCst) != gen {
        return;
    }
    let failed = {
        let mut t = state.tunnel.lock().unwrap();
        // Intentional restarts bump the generation before killing the child,
        // so any exit that reaches here is a real failure, including during
        // the Stopped/NeedsLogin handshake.
        let failed = !matches!(t.state.as_str(), "Error" | "NotStarted" | "Direct");
        if failed {
            t.state = "Error".into();
            t.error = Some(format!(
                "Tunnel helper exited (code {})",
                code.map(|c| c.to_string()).unwrap_or_else(|| "?".into())
            ));
        }
        failed
    };
    if failed {
        emit_state(app);
        show_main_local(app, "status");
    }
}

#[tauri::command]
fn app_state(state: tauri::State<'_, AppState>) -> StateDto {
    state_dto(&state)
}

#[tauri::command]
fn save_config(
    app: AppHandle,
    address: String,
    port: Option<u16>,
    use_embedded_tailnet: bool,
    local_port: u16,
    device_name: String,
) -> Result<StateDto, String> {
    let state = app.state::<AppState>();
    let server_url = build_server_url(&address, port)?;
    // The embedded tsnet node cannot dial loopback; a local server loads directly.
    let loopback = Url::parse(&server_url).map(|u| is_loopback_url(&u)).unwrap_or(false);
    let mut cfg = Config {
        server_url,
        use_embedded_tailnet: if loopback { false } else { use_embedded_tailnet },
        local_port: if local_port < 1024 {
            DEFAULT_LOCAL_PORT
        } else {
            local_port
        },
        device_name: device_name.trim().to_string(),
    };
    cfg.sanitize();
    cfg.save(&state.config_path)
        .map_err(|e| format!("Cannot write config: {e}"))?;
    *state.config.lock().unwrap() = cfg;
    apply(&app);
    Ok(state_dto(&state))
}

#[tauri::command]
fn submit_sign_in_link(app: AppHandle, link: String) -> Result<StateDto, String> {
    let state = app.state::<AppState>();
    let trimmed = link.trim();
    let u = Url::parse(trimmed).map_err(|_| "That is not a valid link".to_string())?;
    if u.scheme() != "https" && u.scheme() != "http" {
        return Err("The link must be an http or https URL".into());
    }
    if !is_sign_in_path(u.path()) {
        return Err("That is not a Pi Roam sign-in link".into());
    }
    let host = u
        .host_str()
        .filter(|h| !h.is_empty())
        .ok_or("The link has no host name")?
        .to_lowercase();
    let default_port = if u.scheme() == "https" { 443 } else { 80 };
    let port = u.port().unwrap_or(default_port);
    let server_url = format!("{}://{}:{}", u.scheme(), host, port);
    let path = path_with_query_fragment(&u);

    let previous = state.config.lock().unwrap().server_url.clone();
    // A loopback owner link keeps the already-configured server: the same
    // path and token work on any host name Pi answers on.
    let keep_configured = is_loopback_url(&u) && !previous.is_empty();
    let changed = !keep_configured
        && normalize_server_url(&previous).as_deref() != Some(server_url.as_str());
    state.tunnel.lock().unwrap().pending_path = Some(path);
    if changed {
        let mut cfg = state.config.lock().unwrap().clone();
        cfg.server_url = server_url;
        if is_loopback_url(&u) {
            cfg.use_embedded_tailnet = false;
        }
        cfg.save(&state.config_path)
            .map_err(|e| format!("Cannot write config: {e}"))?;
        *state.config.lock().unwrap() = cfg;
        apply(&app);
        return Ok(state_dto(&state));
    }
    let tunnel_state = state.tunnel.lock().unwrap().state.clone();
    match tunnel_state.as_str() {
        "Running" | "Direct" => navigate_main_to_app(&app),
        "Error" | "NotStarted" => apply(&app),
        _ => {}
    }
    Ok(state_dto(&state))
}

#[tauri::command]
fn forget_tunnel(app: AppHandle) -> Result<StateDto, String> {
    let state = app.state::<AppState>();
    state.generation.fetch_add(1, Ordering::SeqCst);
    stop_sidecar(&state);
    let dir = state.state_dir.clone();
    if dir.exists() {
        std::fs::remove_dir_all(&dir)
            .map_err(|e| format!("Cannot remove tailnet state: {e}"))?;
    }
    apply(&app);
    Ok(state_dto(&state))
}

#[tauri::command]
fn reconnect(app: AppHandle) -> StateDto {
    let state = app.state::<AppState>();
    apply(&app);
    state_dto(&state)
}

#[tauri::command]
fn open_settings(app: AppHandle, focus: Option<String>) {
    if let Some(w) = app.get_webview_window("settings") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
        return;
    }
    let query = match focus.as_deref() {
        Some(f) if !f.is_empty() => format!("index.html?view=settings&focus={f}"),
        _ => "index.html?view=settings".to_string(),
    };
    let guard_app = app.clone();
    let newwin_app = app.clone();
    let builder = WebviewWindowBuilder::new(
        app.app_handle(),
        "settings",
        WebviewUrl::App(query.into()),
    )
    .title("Pi Roam Settings")
    .inner_size(560.0, 760.0)
    .min_inner_size(420.0, 480.0)
    .on_navigation(move |url| settings_guard(&guard_app, url))
    .on_new_window(move |url, _| {
        open_external_url(&newwin_app, url.as_str());
        NewWindowResponse::Deny
    });
    if let Ok(w) = builder.build() {
        let _ = w.set_focus();
    }
}

#[tauri::command]
fn close_settings(app: AppHandle) {
    if let Some(w) = app.get_webview_window("settings") {
        let _ = w.close();
    }
}

#[tauri::command]
fn open_external(app: AppHandle, url: String) -> Result<(), String> {
    let parsed = Url::parse(&url).map_err(|_| "Not a valid URL".to_string())?;
    match parsed.scheme() {
        "http" | "https" | "mailto" => {
            app.opener()
                .open_url(url, None::<&str>)
                .map_err(|e| e.to_string())
        }
        _ => Err("Only http, https and mailto links open in the browser".into()),
    }
}

fn build_menu(app: &AppHandle) -> tauri::Result<Menu<tauri::Wry>> {
    let settings = MenuItemBuilder::with_id("settings", "Settings…")
        .accelerator("CmdOrCtrl+,")
        .build(app)?;
    let signin = MenuItemBuilder::with_id("signin", "Sign in with link…")
        .accelerator("CmdOrCtrl+Shift+L")
        .build(app)?;
    let quit = MenuItemBuilder::with_id("quit", "Quit")
        .accelerator("CmdOrCtrl+Q")
        .build(app)?;
    let reload = MenuItemBuilder::with_id("reload", "Reload")
        .accelerator("CmdOrCtrl+R")
        .build(app)?;

    let app_menu = SubmenuBuilder::new(app, "Pi Roam")
        .about(None)
        .separator()
        .item(&settings)
        .item(&signin)
        .separator()
        .item(&quit)
        .build()?;
    let edit_menu = SubmenuBuilder::new(app, "Edit")
        .undo()
        .redo()
        .separator()
        .cut()
        .copy()
        .paste()
        .select_all()
        .build()?;
    let view_menu = SubmenuBuilder::new(app, "View")
        .item(&reload)
        .separator()
        .fullscreen()
        .build()?;

    MenuBuilder::new(app)
        .item(&app_menu)
        .item(&edit_menu)
        .item(&view_menu)
        .build()
}

pub fn run() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.unminimize();
                let _ = w.show();
                let _ = w.set_focus();
            }
        }))
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_shell::init())
        .on_menu_event(|app, event| match event.id().as_ref() {
            "settings" => open_settings(app.clone(), None),
            "signin" => open_settings(app.clone(), Some("signin".into())),
            "reload" => {
                if let Some(w) = app.get_webview_window("main") {
                    let _ = w.reload();
                }
            }
            "quit" => app.exit(0),
            _ => {}
        })
        .invoke_handler(tauri::generate_handler![
            app_state,
            save_config,
            submit_sign_in_link,
            forget_tunnel,
            reconnect,
            open_settings,
            close_settings,
            open_external
        ])
        .setup(|app| {
            let handle = app.handle().clone();
            let config_path = handle
                .path()
                .app_config_dir()
                .unwrap_or_else(|_| PathBuf::from("."))
                .join("config.json");
            let state_dir = handle
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| PathBuf::from("."))
                .join("tsnet");
            let cfg = Config::load(&config_path);
            app.manage(AppState {
                config: Mutex::new(cfg),
                config_path,
                state_dir,
                local_origin: Mutex::new(String::new()),
                tunnel: Mutex::new(Tunnel {
                    state: "NotStarted".into(),
                    ..Default::default()
                }),
                child: Mutex::new(None),
                generation: AtomicU64::new(0),
            });

            let menu = build_menu(&handle)?;
            app.set_menu(menu)?;

            let guard_app = handle.clone();
            let newwin_app = handle.clone();
            let open_endpoint = start_open_bridge(handle.clone()).unwrap_or_default();
            let link_guard = include_str!("link_guard.js").replace("__OPEN_ENDPOINT__", &open_endpoint);
            let main = WebviewWindowBuilder::new(
                handle.app_handle(),
                "main",
                WebviewUrl::App("index.html".into()),
            )
            .title("Pi Roam")
            .inner_size(1280.0, 860.0)
            .min_inner_size(420.0, 420.0)
            .on_navigation(move |url| main_guard(&guard_app, url))
            .on_new_window(move |url, _| {
                open_external_url(&newwin_app, url.as_str());
                NewWindowResponse::Deny
            })
            .initialization_script(link_guard)
            .build()?;

            let local_origin = local_origin_of(&main.url()?);
            {
                let state = handle.state::<AppState>();
                *state.local_origin.lock().unwrap() = local_origin;
            }
            apply(&handle);
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("error while building Pi Roam");
    app.run(|handle, event| {
        if let tauri::RunEvent::Exit = event {
            let state = handle.state::<AppState>();
            stop_sidecar(&state);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::percent_decode;

    #[test]
    fn decodes_query_escapes() {
        assert_eq!(percent_decode("mailto%3Aa%40b.cl"), "mailto:a@b.cl");
        assert_eq!(
            percent_decode("https%3A%2F%2Fexample.com%2Fa%20b"),
            "https://example.com/a b"
        );
        assert_eq!(percent_decode("bad%ZZ"), "bad%ZZ");
    }
}
