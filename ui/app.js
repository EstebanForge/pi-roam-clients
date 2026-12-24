const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

const $ = (id) => document.getElementById(id);

let state = null;
let currentView = "setup";

function showView(view) {
  currentView = view;
  for (const name of ["setup", "status", "settings"]) {
    $(`view-${name}`).hidden = name !== view;
  }
}

function setError(id, message) {
  const el = $(id);
  el.textContent = message || "";
  el.hidden = !message;
}

function stateLabel(tunnel) {
  switch (tunnel.state) {
    case "Starting":
      return ["Connecting…", "Starting the embedded Tailscale tunnel."];
    case "NeedsLogin":
      return [
        "Approve this device in Tailscale",
        "This computer joins your tailnet as its own device. Open the Tailscale sign-in page and approve it. The app connects automatically after approval.",
      ];
    case "Running":
      return ["Connected", "Opening Pi Roam…"];
    case "Direct":
      return ["Connected", "Opening Pi Roam through your Tailscale VPN."];
    case "Error":
      return ["Tunnel error", "The embedded tunnel could not connect."];
    default:
      return ["Not connected", "The tunnel is not running."];
  }
}

function renderTunnel(tunnel, prefix) {
  const [title, text] = stateLabel(tunnel);
  if (prefix === "status") {
    $("status-title").textContent = title;
    $("status-text").textContent = text;
  } else {
    $("settings-tunnel-state").textContent = `${title}. ${text}`;
  }

  const authBox = $(`${prefix}-auth`);
  const authUrl = $(`${prefix}-auth-url`);
  if (tunnel.auth_url) {
    authUrl.textContent = tunnel.auth_url;
    authBox.hidden = false;
  } else {
    authBox.hidden = true;
  }

  const errId = prefix === "status" ? "status-error" : "settings-tunnel-error";
  if (tunnel.state === "Error") {
    setError(errId, tunnel.error || "The tunnel helper failed.");
  } else {
    setError(errId, "");
  }
}

function fillSetupForm(cfg) {
  $("setup-address").value = cfg.host || "";
  $("setup-port").value = cfg.port || 48444;
  $("setup-embedded").checked = cfg.use_embedded_tailnet !== false;
  $("setup-device").value = cfg.device_name || "";
  $("setup-local-port").value = cfg.local_port || 7832;
}

function fillSettingsForm(cfg) {
  $("settings-address").value = cfg.host || "";
  $("settings-port").value = cfg.port || 48444;
  $("settings-embedded").checked = cfg.use_embedded_tailnet !== false;
  $("settings-device").value = cfg.device_name || "";
  $("settings-local-port").value = cfg.local_port || 7832;
}

function render(newState) {
  state = newState;
  $("settings-config-path").textContent = state.config_path;
  $("settings-state-dir").textContent = state.state_dir;

  if (currentView === "settings") {
    fillSettingsForm(state.config);
    renderTunnel(state.tunnel, "settings");
    return;
  }
  if (currentView === "setup") {
    if (!$("setup-address").value) fillSetupForm(state.config);
    return;
  }
  if (currentView === "status") {
    renderTunnel(state.tunnel, "status");
  }
}

async function refresh() {
  const s = await invoke("app_state");
  render(s);
  return s;
}

async function copyText(text, button) {
  try {
    await navigator.clipboard.writeText(text);
    const old = button.textContent;
    button.textContent = "Copied";
    setTimeout(() => (button.textContent = old), 1500);
  } catch {
    button.textContent = "Copy failed";
  }
}

async function wire() {
  const params = new URLSearchParams(location.search);
  const view = params.get("view");
  const initial = await invoke("app_state");

  if (view === "settings") {
    showView("settings");
    render(initial);
    if (params.get("focus") === "signin") {
      $("settings-signin-title").scrollIntoView({ block: "start" });
      $("settings-link").focus();
    }
  } else if (view === "status" || (initial.configured && view !== "setup")) {
    showView("status");
    render(initial);
  } else {
    showView("setup");
    render(initial);
    $("setup-address").focus();
  }

  await listen("tunnel-state", (event) => {
    if (!state) return;
    state.tunnel = event.payload;
    render(state);
  });

  $("setup-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    setError("setup-error", "");
    try {
      const next = await invoke("save_config", {
        address: $("setup-address").value,
        port: parseInt($("setup-port").value, 10) || null,
        useEmbeddedTailnet: $("setup-embedded").checked,
        localPort: parseInt($("setup-local-port").value, 10) || 7832,
        deviceName: $("setup-device").value,
      });
      state = next;
    } catch (err) {
      setError("setup-error", String(err));
    }
  });

  $("setup-link-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    setError("setup-link-error", "");
    try {
      const next = await invoke("submit_sign_in_link", { link: $("setup-link").value });
      state = next;
    } catch (err) {
      setError("setup-link-error", String(err));
    }
  });

  $("status-link-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    setError("status-link-error", "");
    try {
      state = await invoke("submit_sign_in_link", { link: $("status-link").value });
      $("status-link").value = "";
    } catch (err) {
      setError("status-link-error", String(err));
    }
  });

  $("status-open-auth").addEventListener("click", () => {
    if (state?.tunnel?.auth_url) invoke("open_external", { url: state.tunnel.auth_url });
  });
  $("status-copy-auth").addEventListener("click", () => {
    if (state?.tunnel?.auth_url) copyText(state.tunnel.auth_url, $("status-copy-auth"));
  });
  $("status-retry").addEventListener("click", async () => {
    state = await invoke("reconnect");
    render(state);
  });
  $("status-settings").addEventListener("click", () => invoke("open_settings", { focus: null }));

  $("settings-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    setError("settings-error", "");
    $("settings-saved").hidden = true;
    try {
      state = await invoke("save_config", {
        address: $("settings-address").value,
        port: parseInt($("settings-port").value, 10) || null,
        useEmbeddedTailnet: $("settings-embedded").checked,
        localPort: parseInt($("settings-local-port").value, 10) || 7832,
        deviceName: $("settings-device").value,
      });
      render(state);
      $("settings-saved").hidden = false;
    } catch (err) {
      setError("settings-error", String(err));
    }
  });

  $("settings-link-form").addEventListener("submit", async (event) => {
    event.preventDefault();
    setError("settings-link-error", "");
    try {
      state = await invoke("submit_sign_in_link", { link: $("settings-link").value });
      $("settings-link").value = "";
      render(state);
    } catch (err) {
      setError("settings-link-error", String(err));
    }
  });

  $("settings-open-auth").addEventListener("click", () => {
    if (state?.tunnel?.auth_url) invoke("open_external", { url: state.tunnel.auth_url });
  });
  $("settings-copy-auth").addEventListener("click", () => {
    if (state?.tunnel?.auth_url) copyText(state.tunnel.auth_url, $("settings-copy-auth"));
  });
  $("settings-reconnect").addEventListener("click", async () => {
    state = await invoke("reconnect");
    render(state);
  });
  $("settings-forget").addEventListener("click", async () => {
    if (!window.confirm("Forget this app's tailnet device? You will approve a new device next time.")) return;
    try {
      state = await invoke("forget_tunnel");
      render(state);
    } catch (err) {
      setError("settings-error", String(err));
    }
  });
  $("settings-close").addEventListener("click", () => invoke("close_settings"));
}

wire().catch((err) => {
  document.body.textContent = `Pi Roam shell error: ${err}`;
});
