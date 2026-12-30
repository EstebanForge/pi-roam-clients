const { invoke } = window.__TAURI__.core;
const { listen } = window.__TAURI__.event;

const $ = (id) => document.getElementById(id);

let state = null;
let currentView = "setup";
let slowTimer = null;
let slowArmed = false;
let slowShown = false;

const SLOW_HINT_MS = 15000;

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

// tsnet reports backend states; NoState/Stopped are the brief handshake
// phase before the node reaches Running, not a dead tunnel.
function statusModel(tunnel, cfg) {
  const host = cfg?.host
    ? `${cfg.host}${cfg.port && cfg.port !== 443 ? `:${cfg.port}` : ""}`
    : "";
  // waiting: the app is working on its own, so a slow hint and Retry appear
  // after a while. Approval states wait on a person instead and keep Retry.
  switch (tunnel.state) {
    case "Running":
      return { tone: "ok", busy: true, waiting: true, retry: false, title: "Connected", text: "Opening Pi Roam…" };
    case "Direct":
      return {
        tone: "ok",
        busy: false,
        waiting: false,
        retry: true,
        title: "Connected",
        text: "Opening Pi Roam through your Tailscale VPN.",
      };
    case "NeedsLogin":
      return {
        tone: "warn",
        busy: true,
        waiting: false,
        retry: true,
        title: "Approve this device in Tailscale",
        text: "This computer joins your tailnet as its own device. Open the Tailscale sign-in page and approve it. The app connects automatically after approval.",
      };
    case "NeedsMachineAuth":
      return {
        tone: "warn",
        busy: true,
        waiting: false,
        retry: true,
        title: "Approve this device in Tailscale",
        text: "A tailnet admin needs to approve this device in the Tailscale admin console. The app connects automatically after approval.",
      };
    case "Error":
      return {
        tone: "error",
        busy: false,
        waiting: false,
        retry: true,
        title: "Tunnel error",
        text: "The embedded tunnel could not connect.",
      };
    case "Starting":
    case "NoState":
    case "Stopped":
    case "":
      return {
        tone: "busy",
        busy: true,
        waiting: true,
        retry: false,
        title: "Connecting to your tailnet…",
        text: host
          ? `Setting up the private tunnel from this computer to ${host}. No Tailscale app is needed.`
          : "Setting up the embedded Tailscale tunnel. No Tailscale app is needed.",
      };
    case "NotStarted":
      return {
        tone: "warn",
        busy: false,
        waiting: false,
        retry: true,
        title: "Tunnel not started",
        text: "Save the server address in Settings to connect.",
      };
    default:
      return {
        tone: "warn",
        busy: false,
        waiting: false,
        retry: true,
        title: "Tunnel not connected",
        text: `The tunnel is in state “${tunnel.state}”. Retry or check Settings.`,
      };
  }
}

function renderAuth(tunnel, prefix) {
  const authBox = $(`${prefix}-auth`);
  const authUrl = $(`${prefix}-auth-url`);
  if (tunnel.auth_url) {
    authUrl.textContent = tunnel.auth_url;
    authBox.hidden = false;
  } else {
    authBox.hidden = true;
  }
}

function clearSlow() {
  clearTimeout(slowTimer);
  slowTimer = null;
  slowArmed = false;
  slowShown = false;
  $("status-slow").hidden = true;
}

function renderStatus(tunnel, cfg) {
  const m = statusModel(tunnel, cfg);
  $("view-status").dataset.tone = m.tone;
  $("status-title").textContent = m.title;
  $("status-text").textContent = m.text;
  $("status-spinner").hidden = !m.busy;
  renderAuth(tunnel, "status");
  setError(
    "status-error",
    tunnel.state === "Error" ? tunnel.error || "The tunnel helper failed." : ""
  );

  if (m.waiting) {
    // Arm once per connecting phase: state changes within the handshake
    // (Starting -> NoState -> Stopped) must not restart the clock.
    if (!slowArmed) {
      slowArmed = true;
      slowShown = false;
      slowTimer = setTimeout(() => {
        slowShown = true;
        if (currentView === "status") {
          $("status-slow").hidden = false;
          $("status-retry").hidden = false;
        }
      }, SLOW_HINT_MS);
    }
    $("status-retry").hidden = !slowShown;
  } else {
    clearSlow();
    $("status-retry").hidden = !m.retry;
  }
}

function renderSettingsTunnel(tunnel, cfg) {
  const m = statusModel(tunnel, cfg);
  $("settings-tunnel-state").textContent = `${m.title.replace(/…$/, "")}. ${m.text}`;
  renderAuth(tunnel, "settings");
  setError(
    "settings-tunnel-error",
    tunnel.state === "Error" ? tunnel.error || "The tunnel helper failed." : ""
  );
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
    renderSettingsTunnel(state.tunnel, state.config);
    return;
  }
  if (currentView === "setup") {
    if (!$("setup-address").value) fillSetupForm(state.config);
    return;
  }
  if (currentView === "status") {
    renderStatus(state.tunnel, state.config);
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

  // Register before the snapshot: the sidecar only emits changes, so an
  // event that lands between the snapshot and the listener would be lost.
  await listen("tunnel-state", (event) => {
    if (!state) return;
    state.tunnel = event.payload;
    render(state);
  });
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
