use serde::{Deserialize, Serialize};
use std::path::Path;
use url::Url;

pub const DEFAULT_PORT: u16 = 48444;
pub const DEFAULT_LOCAL_PORT: u16 = 7832;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Config {
    #[serde(default)]
    pub server_url: String,
    #[serde(default = "default_true")]
    pub use_embedded_tailnet: bool,
    #[serde(default = "default_local_port")]
    pub local_port: u16,
    #[serde(default)]
    pub device_name: String,
}

fn default_true() -> bool {
    true
}

fn default_local_port() -> u16 {
    DEFAULT_LOCAL_PORT
}

impl Default for Config {
    fn default() -> Self {
        Self {
            server_url: String::new(),
            use_embedded_tailnet: true,
            local_port: DEFAULT_LOCAL_PORT,
            device_name: String::new(),
        }
    }
}

impl Config {
    pub fn load(path: &Path) -> Self {
        if !path.exists() {
            let cfg = Config::default();
            let _ = write_template(path);
            return cfg;
        }
        let text = std::fs::read_to_string(path).unwrap_or_default();
        let mut cfg: Config = serde_json::from_str(&text).unwrap_or_default();
        cfg.sanitize();
        cfg
    }

    pub(crate) fn sanitize(&mut self) {
        let raw = self.server_url.trim().trim_end_matches('/').to_string();
        self.server_url = if raw.is_empty() {
            String::new()
        } else {
            normalize_server_url(&raw).unwrap_or(raw)
        };
        if self.local_port < 1024 {
            self.local_port = DEFAULT_LOCAL_PORT;
        }
        self.device_name = self.device_name.trim().to_string();
    }

    pub fn is_configured(&self) -> bool {
        !self.server_url.is_empty() && normalize_server_url(&self.server_url).is_some()
    }

    pub fn save(&self, path: &Path) -> std::io::Result<()> {
        if let Some(dir) = path.parent() {
            std::fs::create_dir_all(dir)?;
        }
        let mut cfg = self.clone();
        cfg.sanitize();
        let json = serde_json::json!({
            "_help": {
                "server_url": "Your Pi Roam server's HTTPS URL (the tailscale serve address), e.g. https://mybox.tailnet.ts.net:48444",
                "use_embedded_tailnet": "true: the app joins your tailnet itself (no Tailscale VPN app). false: use the machine's Tailscale VPN and load server_url directly.",
                "local_port": "Loopback port for the embedded tunnel. Change only if another app uses this port.",
                "device_name": "Tailscale device name. Empty: pi-roam-<computer name>."
            },
            "server_url": cfg.server_url,
            "use_embedded_tailnet": cfg.use_embedded_tailnet,
            "local_port": cfg.local_port,
            "device_name": cfg.device_name
        });
        let mut text = serde_json::to_string_pretty(&json).unwrap_or_default();
        text.push('\n');
        std::fs::write(path, text)
    }
}

fn write_template(path: &Path) -> std::io::Result<()> {
    Config::default().save(path)
}

/// Turns user input into a canonical server origin: bare hosts get https,
/// and a missing port becomes DEFAULT_PORT. None when unusable.
pub fn normalize_server_url(raw: &str) -> Option<String> {
    let text = raw.trim().trim_end_matches('/');
    if text.is_empty() {
        return None;
    }
    let with_scheme = if text.contains("://") {
        text.to_string()
    } else {
        format!("https://{text}")
    };
    let u = Url::parse(&with_scheme).ok()?;
    let scheme = u.scheme().to_lowercase();
    if scheme != "https" && scheme != "http" {
        return None;
    }
    let host = u.host_str()?.to_lowercase();
    if host.is_empty() {
        return None;
    }
    let port = u.port().unwrap_or(DEFAULT_PORT);
    Some(format!("{scheme}://{host}:{port}"))
}

/// Builds the server origin from a setup form's address + optional port.
/// An explicit port inside the address wins over the port field.
pub fn build_server_url(address: &str, port: Option<u16>) -> Result<String, String> {
    let text = address.trim().trim_end_matches('/');
    if text.is_empty() {
        return Err("Enter your Pi Roam server address".into());
    }
    let with_scheme = if text.contains("://") {
        text.to_string()
    } else {
        format!("https://{text}")
    };
    let mut u = Url::parse(&with_scheme).map_err(|_| "That address is not a valid URL".to_string())?;
    let scheme = u.scheme().to_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("The address must start with https:// or http://".into());
    }
    if u.host_str().unwrap_or("").is_empty() {
        return Err("The address has no host name".into());
    }
    let port = match u.port() {
        Some(p) => p,
        None => port.unwrap_or(DEFAULT_PORT),
    };
    if port < 1 {
        return Err("Enter a valid port".into());
    }
    let _ = u.set_port(Some(port));
    let host = u.host_str().unwrap_or("").to_lowercase();
    Ok(format!("{scheme}://{host}:{port}"))
}

/// scheme://host[:port] in lowercase, omitting default ports. None when unparseable.
pub fn origin_of(raw: &str) -> Option<String> {
    let u = Url::parse(raw).ok()?;
    let scheme = u.scheme().to_lowercase();
    if scheme != "https" && scheme != "http" {
        return None;
    }
    let host = u.host_str()?.to_lowercase();
    if host.is_empty() {
        return None;
    }
    let default_port = if scheme == "https" { 443 } else { 80 };
    let port = u.port().unwrap_or(default_port);
    if port == default_port {
        Some(format!("{scheme}://{host}"))
    } else {
        Some(format!("{scheme}://{host}:{port}"))
    }
}

/// Path, query and fragment of an absolute URL, still percent-encoded.
pub fn path_with_query_fragment(u: &Url) -> String {
    let mut s = String::from(u.path());
    if s.is_empty() {
        s.push('/');
    }
    if let Some(q) = u.query() {
        s.push('?');
        s.push_str(q);
    }
    if let Some(f) = u.fragment() {
        s.push('#');
        s.push_str(f);
    }
    s
}

/// Splits a canonical server URL into the setup form's host and port.
pub fn split_host_port(server_url: &str) -> (String, u16) {
    match Url::parse(server_url) {
        Ok(u) => {
            let host = u.host_str().unwrap_or("").to_string();
            let port = u.port().unwrap_or(DEFAULT_PORT);
            (host, port)
        }
        Err(_) => (server_url.to_string(), DEFAULT_PORT),
    }
}

/// Rebuilds an absolute URL on `origin` from a link on the server origin.
pub fn rewrite_on_origin(link: &Url, origin: &str) -> Option<String> {
    let base = origin.trim_end_matches('/');
    Some(format!("{base}{}", path_with_query_fragment(link)))
}

/// True when the URL host is a loopback name or address.
pub fn is_loopback_url(u: &Url) -> bool {
    matches!(u.host_str(), Some("localhost") | Some("127.0.0.1") | Some("[::1]") | Some("::1"))
}

pub fn is_sign_in_path(path: &str) -> bool {
    path.starts_with("/_pi-roam/sign-in/")
        || path.starts_with("/_pi-roam/invite/")
        || path.starts_with("/_p4/sign-in/")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_bare_host_to_https_and_default_port() {
        assert_eq!(
            normalize_server_url("mybox.tailnet.ts.net"),
            Some("https://mybox.tailnet.ts.net:48444".into())
        );
        assert_eq!(
            normalize_server_url("https://mybox.tailnet.ts.net:48444/"),
            Some("https://mybox.tailnet.ts.net:48444".into())
        );
        assert_eq!(
            normalize_server_url("https://mybox.tailnet.ts.net:8443"),
            Some("https://mybox.tailnet.ts.net:8443".into())
        );
        assert_eq!(normalize_server_url("ftp://host"), None);
        assert_eq!(normalize_server_url(""), None);
    }

    #[test]
    fn build_server_url_respects_explicit_port_in_address() {
        assert_eq!(
            build_server_url("mybox.tailnet.ts.net", None),
            Ok("https://mybox.tailnet.ts.net:48444".into())
        );
        assert_eq!(
            build_server_url("mybox.tailnet.ts.net", Some(8443)),
            Ok("https://mybox.tailnet.ts.net:8443".into())
        );
        assert_eq!(
            build_server_url("https://mybox.tailnet.ts.net:9000", Some(8443)),
            Ok("https://mybox.tailnet.ts.net:9000".into())
        );
        assert!(build_server_url("", Some(48444)).is_err());
    }

    #[test]
    fn origin_omits_default_ports() {
        assert_eq!(origin_of("https://host:443/x"), Some("https://host".into()));
        assert_eq!(origin_of("https://host:48444/x"), Some("https://host:48444".into()));
        assert_eq!(origin_of("http://127.0.0.1:7832/x"), Some("http://127.0.0.1:7832".into()));
        assert_eq!(origin_of("not a url"), None);
    }

    #[test]
    fn path_keeps_query_and_fragment() {
        let u = Url::parse("https://h:48444/_pi-roam/sign-in/link/?a=1#tok").unwrap();
        assert_eq!(path_with_query_fragment(&u), "/_pi-roam/sign-in/link/?a=1#tok");
        assert_eq!(
            rewrite_on_origin(&u, "http://127.0.0.1:7832"),
            Some("http://127.0.0.1:7832/_pi-roam/sign-in/link/?a=1#tok".into())
        );
    }

    #[test]
    fn loopback_hosts() {
        assert!(is_loopback_url(&Url::parse("http://127.0.0.1:8799/x").unwrap()));
        assert!(is_loopback_url(&Url::parse("http://localhost:8799/x").unwrap()));
        assert!(!is_loopback_url(&Url::parse("https://box.tailnet.ts.net:48444/x").unwrap()));
    }

    #[test]
    fn sign_in_paths() {
        assert!(is_sign_in_path("/_pi-roam/sign-in/link/"));
        assert!(is_sign_in_path("/_pi-roam/invite/abc"));
        assert!(is_sign_in_path("/_p4/sign-in/owner/"));
        assert!(!is_sign_in_path("/api/sessions"));
    }

    #[test]
    fn split_host_port_roundtrip() {
        assert_eq!(
            split_host_port("https://mybox.tailnet.ts.net:48444"),
            ("mybox.tailnet.ts.net".into(), 48444)
        );
    }
}
