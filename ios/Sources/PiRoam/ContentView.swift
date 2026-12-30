import Combine
import SwiftUI
import UIKit

@MainActor
final class AppModel: ObservableObject {
    @Published var config: AppConfig
    @Published var webURL: URL?
    @Published var webError: String?
    @Published var reloadKey = 0
    @Published var pendingPath: String?
    @Published var errorMessage = ""
    @Published var showingSettings = false
    let tunnel = TunnelModel()

    private var watchTask: Task<Void, Never>?
    private var tunnelSink: AnyCancellable?

    init() {
        config = ConfigStore.load()
        // TunnelModel is nested; forward its changes so views watching AppModel redraw.
        tunnelSink = tunnel.objectWillChange.sink { [weak self] _ in
            Task { @MainActor in
                self?.objectWillChange.send()
            }
        }
        if config.configured { start() }
    }

    var loopbackOrigin: String { "http://127.0.0.1:\(config.localPort)" }
    var serverOrigin: String? { originOfString(config.serverUrl) }

    func start() {
        watchTask?.cancel()
        webURL = nil
        webError = nil
        guard config.configured else { return }
        if !config.useEmbeddedTailnet {
            tunnel.stop()
            openWeb(base: config.serverUrl)
            return
        }
        let device = config.deviceName.isEmpty ? defaultDeviceName() : config.deviceName
        tunnel.start(config, deviceName: device)
        watchTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 700_000_000)
                guard let self else { return }
                if self.tunnel.state == "Running", !self.tunnel.proxyUrl.isEmpty {
                    if self.webURL == nil {
                        self.openWeb(base: self.tunnel.proxyUrl)
                    }
                } else if self.webURL != nil, self.tunnel.state == "NeedsLogin" || self.tunnel.state == "Error" {
                    self.webURL = nil
                }
            }
        }
    }

    func stop() {
        watchTask?.cancel()
        tunnel.stop()
        webURL = nil
        webError = nil
    }

    func handleActive() {
        guard config.configured else { return }
        if config.useEmbeddedTailnet {
            if tunnel.state != "Running" || tunnel.proxyUrl.isEmpty {
                start()
            } else if webURL != nil {
                reloadKey += 1
            }
        } else if webURL != nil {
            reloadKey += 1
        }
    }

    func openWeb(base: String) {
        let trimmed = base.hasSuffix("/") ? String(base.dropLast()) : base
        let path = pendingPath ?? "/"
        pendingPath = nil
        webError = nil
        webURL = URL(string: trimmed + (path.hasPrefix("/") ? path : "/" + path))
    }

    func submitSignInLink(_ raw: String) -> String? {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = URL(string: text),
              let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http",
              let host = url.host, !host.isEmpty,
              isSignInPath(url.path)
        else {
            return "That is not a Pi Roam sign-in link"
        }
        let defaultPort = scheme == "https" ? 443 : 80
        let port = url.port ?? defaultPort
        let server = "\(scheme)://\(formatHost(host)):\(port)"
        let path = pathWithQueryFragment(url)
        let loopback = isLoopbackHost(host)
        if loopback && config.configured {
            pendingPath = path
        } else if normalizeServerUrl(config.serverUrl) != server {
            config.serverUrl = server
            if loopback { config.useEmbeddedTailnet = false }
            ConfigStore.save(config)
            pendingPath = path
            start()
            return nil
        } else {
            pendingPath = path
        }
        if config.useEmbeddedTailnet {
            if tunnel.state == "Running", !tunnel.proxyUrl.isEmpty {
                openWeb(base: tunnel.proxyUrl)
            } else if tunnel.state == "Error" || tunnel.state == "NotStarted" {
                start()
            }
        } else {
            openWeb(base: config.serverUrl)
        }
        return nil
    }

    @discardableResult
    func saveAndReconnect(address: String, port: String, embedded: Bool, localPort: String, deviceName: String) -> Bool {
        guard let server = buildServerUrl(address, port: port) else {
            errorMessage = "Enter a valid Pi Roam server address (https, or http on loopback)"
            return false
        }
        errorMessage = ""
        var next = AppConfig()
        next.serverUrl = server
        next.useEmbeddedTailnet = embedded
        next.localPort = Int(localPort).flatMap { $0 >= 1024 && $0 <= 65535 ? $0 : nil } ?? 7832
        next.deviceName = deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
        config = next
        ConfigStore.save(next)
        start()
        return true
    }

    func forgetTunnel() {
        watchTask?.cancel()
        webURL = nil
        webError = nil
        tunnel.forget()
        start()
    }

    private func defaultDeviceName() -> String {
        let raw = UIDevice.current.name.lowercased()
        let safe = String(raw.map { $0.isLetter || $0.isNumber || $0 == "-" ? $0 : "-" })
        return "pi-roam-" + (safe.isEmpty ? "ios" : String(safe.prefix(24)))
    }
}

struct ContentView: View {
    @ObservedObject var model: AppModel
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            if let url = model.webURL {
                ZStack(alignment: .topTrailing) {
                    WebView(
                        url: url,
                        serverOrigin: model.serverOrigin,
                        embedded: model.config.useEmbeddedTailnet,
                        loopbackOrigin: model.loopbackOrigin,
                        reloadKey: model.reloadKey,
                        onLoad: { error in model.webError = error }
                    )
                    .ignoresSafeArea(edges: .bottom)
                    if let error = model.webError {
                        LoadErrorView(model: model, message: error)
                    }
                    settingsButton
                }
            } else if model.config.configured {
                StatusView(model: model)
            } else {
                SetupView(model: model)
            }
        }
        .tint(Color("AccentColor"))
        .sheet(isPresented: $model.showingSettings) {
            SettingsView(model: model)
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active {
                model.handleActive()
            }
        }
    }

    private var settingsButton: some View {
        Button {
            model.showingSettings = true
        } label: {
            Image(systemName: "gearshape.fill")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(.primary)
                .frame(width: 40, height: 40)
                .background(.regularMaterial, in: Circle())
                .overlay(Circle().strokeBorder(.primary.opacity(0.08), lineWidth: 0.5))
        }
        .padding(.trailing, 12)
        .padding(.top, 8)
        .accessibilityLabel("Settings")
    }
}

struct BrandMark: View {
    var size: CGFloat = 88

    var body: some View {
        Image("BrandMark")
            .resizable()
            .scaledToFit()
            .frame(width: size, height: size)
            .clipShape(RoundedRectangle(cornerRadius: size * 0.2237, style: .continuous))
            .accessibilityHidden(true)
    }
}

struct InlineError: View {
    let message: String

    var body: some View {
        Label(message, systemImage: "exclamationmark.triangle.fill")
            .font(.footnote)
            .foregroundStyle(.red)
            .fixedSize(horizontal: false, vertical: true)
    }
}

@MainActor
private func statusTitle(_ state: String) -> String {
    switch state {
    case "Starting", "NoState", "Stopped", "": return "Connecting to your tailnet…"
    case "NeedsLogin", "NeedsMachineAuth": return "Approve this device in Tailscale"
    case "Running": return "Connected"
    case "Error": return "Tunnel error"
    case "NotStarted": return "Tunnel not started"
    default: return "Tunnel not connected"
    }
}

@MainActor
private func statusDetail(_ model: AppModel) -> String {
    switch model.tunnel.state {
    case "Starting", "NoState", "Stopped", "":
        return "Setting up the private tunnel to your Pi. No Tailscale app is needed."
    case "NeedsLogin":
        return "Open the Tailscale sign-in page and approve this device. The app connects automatically after approval."
    case "NeedsMachineAuth":
        return "A tailnet admin needs to approve this device in the Tailscale admin console. The app connects automatically after approval."
    case "Running": return "Opening Pi Roam…"
    case "Error": return model.tunnel.error.isEmpty ? "The embedded tunnel could not connect." : model.tunnel.error
    case "NotStarted": return "No tunnel is running. Enter the server address to connect."
    default: return "The tunnel is in state \"\(model.tunnel.state)\". Retry or check Settings."
    }
}

@MainActor
private func statusColor(_ state: String) -> Color {
    switch state {
    case "Running": return .green
    case "NeedsLogin", "NeedsMachineAuth": return .orange
    case "Error": return .red
    default: return .secondary
    }
}

// Handshake phase: no person has to act, so Stop stays reachable.
@MainActor
private func isConnecting(_ state: String) -> Bool {
    ["Starting", "NoState", "Stopped", ""].contains(state)
}

struct LoadErrorView: View {
    @ObservedObject var model: AppModel
    let message: String
    @State private var signInLink = ""
    @State private var linkError = ""

    var body: some View {
        VStack(spacing: 16) {
            Image(systemName: "wifi.exclamationmark")
                .font(.system(size: 40, weight: .regular))
                .foregroundStyle(.secondary)
            VStack(spacing: 6) {
                Text("Pi Roam is unreachable")
                    .font(.title3.bold())
                Text(message)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }
            TextField("Sign-in link", text: $signInLink, prompt: Text("https://…/_pi-roam/sign-in/…"))
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .keyboardType(.URL)
                .padding(12)
                .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            if !linkError.isEmpty {
                InlineError(message: linkError)
            }
            VStack(spacing: 10) {
                Button {
                    model.start()
                } label: {
                    Text("Try Again").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                HStack(spacing: 10) {
                    Button {
                        linkError = model.submitSignInLink(signInLink) ?? ""
                    } label: {
                        Text("Sign In").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                    Button {
                        model.showingSettings = true
                    } label: {
                        Text("Settings").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                }
            }
        }
        .padding(24)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.black.opacity(0.35))
    }
}

struct SetupView: View {
    @ObservedObject var model: AppModel
    @State private var address = ""
    @State private var port = "48444"
    @State private var embedded = true
    @State private var deviceName = ""
    @State private var localPort = "7832"
    @State private var signInLink = ""
    @State private var linkError = ""
    @State private var showingAdvanced = false

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    VStack(spacing: 12) {
                        BrandMark(size: 88)
                        Text("Pi Roam")
                            .font(.title2.bold())
                        Text("Connect to your Pi Roam server.")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    .frame(maxWidth: .infinity)
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets(top: 12, leading: 0, bottom: 4, trailing: 0))
                }

                Section {
                    TextField("Server address", text: $address, prompt: Text("yourbox.your-tailnet.ts.net"))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                        .textContentType(.URL)
                        .submitLabel(.go)
                    TextField("Port", text: $port)
                        .keyboardType(.numberPad)
                } header: {
                    Text("Server")
                } footer: {
                    Text("Bare host names get https and port 48444.")
                }

                Section {
                    Toggle("Use embedded tailnet", isOn: $embedded)
                    DisclosureGroup("Advanced", isExpanded: $showingAdvanced) {
                        TextField("Device name", text: $deviceName, prompt: Text("pi-roam-<model>"))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        TextField("Local port", text: $localPort)
                            .keyboardType(.numberPad)
                    }
                } header: {
                    Text("Tunnel")
                } footer: {
                    Text("Joins your tailnet directly. No Tailscale app needed.")
                }

                Section {
                    TextField("Sign-in link", text: $signInLink, prompt: Text("https://…/_pi-roam/sign-in/…"))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    HStack {
                        PasteButton(payloadType: String.self) { strings in
                            if let text = strings.first {
                                signInLink = text.trimmingCharacters(in: .whitespacesAndNewlines)
                                linkError = ""
                            }
                        }
                        Spacer()
                        Button("Use Link") {
                            linkError = model.submitSignInLink(signInLink) ?? ""
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(signInLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    if !linkError.isEmpty {
                        InlineError(message: linkError)
                    }
                } header: {
                    Text("Sign-in link")
                } footer: {
                    Text("Optional. Paste a link from Pi Roam (Settings, Sign-ins and security, Sign in another device). It also fills in the server address.")
                }

                if !model.errorMessage.isEmpty {
                    Section {
                        InlineError(message: model.errorMessage)
                    }
                }
            }
            .scrollDismissesKeyboard(.interactively)
            .toolbar(.hidden, for: .navigationBar)
            .safeAreaInset(edge: .bottom) {
                Button {
                    model.saveAndReconnect(
                        address: address,
                        port: port,
                        embedded: embedded,
                        localPort: localPort,
                        deviceName: deviceName
                    )
                } label: {
                    Text("Connect")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .padding(.horizontal, 20)
                .padding(.vertical, 12)
                .background(.bar)
            }
        }
    }
}

struct StatusView: View {
    @ObservedObject var model: AppModel
    @State private var signInLink = ""
    @State private var linkError = ""
    @State private var showingSignIn = false

    private var isWorking: Bool {
        isConnecting(model.tunnel.state)
            || ["NeedsLogin", "NeedsMachineAuth", "Running"].contains(model.tunnel.state)
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                BrandMark(size: 96)
                    .padding(.top, 48)
                Text("Pi Roam")
                    .font(.title2.bold())
                    .padding(.top, 20)
                Text(statusTitle(model.tunnel.state))
                    .font(.headline)
                    .padding(.top, 14)
                Text(statusDetail(model))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .padding(.top, 6)
                    .padding(.horizontal, 8)

                if isWorking {
                    ProgressView()
                        .controlSize(.large)
                        .padding(.top, 28)
                } else if model.tunnel.state == "Error" {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.system(size: 30))
                        .foregroundStyle(.orange)
                        .padding(.top, 24)
                }

                VStack(spacing: 12) {
                    if !model.tunnel.authUrl.isEmpty, let url = URL(string: model.tunnel.authUrl) {
                        Button {
                            UIApplication.shared.open(url)
                        } label: {
                            Label("Open Tailscale Sign-in Page", systemImage: "arrow.up.right.square")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        Text(model.tunnel.authUrl)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .textSelection(.enabled)
                            .multilineTextAlignment(.center)
                    }
                    if model.tunnel.authUrl.isEmpty {
                        Button {
                            model.start()
                        } label: {
                            Text("Retry").frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                    } else {
                        Button {
                            model.start()
                        } label: {
                            Text("Retry").frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                    }
                    if isConnecting(model.tunnel.state) {
                        Button {
                            model.stop()
                        } label: {
                            Text("Stop").frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                    }
                    Button {
                        model.showingSettings = true
                    } label: {
                        Text("Settings").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                }
                .padding(.top, 28)
                .padding(.horizontal, 24)

                DisclosureGroup(isExpanded: $showingSignIn) {
                    VStack(alignment: .leading, spacing: 12) {
                        TextField("Sign-in link", text: $signInLink, prompt: Text("https://…/_pi-roam/sign-in/…"))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .keyboardType(.URL)
                            .padding(12)
                            .background(Color(.tertiarySystemFill), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        HStack {
                            PasteButton(payloadType: String.self) { strings in
                                if let text = strings.first {
                                    signInLink = text.trimmingCharacters(in: .whitespacesAndNewlines)
                                    linkError = ""
                                }
                            }
                            Spacer()
                            Button("Sign In") {
                                linkError = model.submitSignInLink(signInLink) ?? ""
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(signInLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }
                        if !linkError.isEmpty {
                            InlineError(message: linkError)
                        }
                    }
                    .padding(.top, 12)
                } label: {
                    Label("Sign in with a link", systemImage: "link")
                        .font(.subheadline.weight(.medium))
                }
                .padding(16)
                .background(
                    Color(.secondarySystemGroupedBackground),
                    in: RoundedRectangle(cornerRadius: 16, style: .continuous)
                )
                .padding(.top, 32)
                .padding(.horizontal, 20)
                .padding(.bottom, 24)
            }
        }
        .scrollDismissesKeyboard(.interactively)
    }
}

struct SettingsView: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var address = ""
    @State private var port = "48444"
    @State private var embedded = true
    @State private var deviceName = ""
    @State private var localPort = "7832"
    @State private var signInLink = ""
    @State private var linkError = ""
    @State private var showingAdvanced = false

    private var appVersion: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    TextField("Tailscale address", text: $address, prompt: Text("yourbox.your-tailnet.ts.net"))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                        .textContentType(.URL)
                    TextField("Port", text: $port)
                        .keyboardType(.numberPad)
                } header: {
                    Text("Server")
                } footer: {
                    Text("Bare host names get https and port 48444.")
                }

                Section {
                    Toggle("Use embedded tailnet", isOn: $embedded)
                    DisclosureGroup("Advanced", isExpanded: $showingAdvanced) {
                        TextField("Device name", text: $deviceName, prompt: Text("pi-roam-<model>"))
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        TextField("Local port", text: $localPort)
                            .keyboardType(.numberPad)
                    }
                } header: {
                    Text("Tunnel")
                } footer: {
                    Text("Joins your tailnet directly. No Tailscale app needed.")
                }

                Section {
                    HStack(spacing: 10) {
                        Circle()
                            .fill(statusColor(model.tunnel.state))
                            .frame(width: 8, height: 8)
                        Text(statusTitle(model.tunnel.state))
                        Spacer()
                    }
                    if !model.tunnel.authUrl.isEmpty, let url = URL(string: model.tunnel.authUrl) {
                        Button("Open Tailscale sign-in page") {
                            UIApplication.shared.open(url)
                        }
                    }
                    if !model.tunnel.error.isEmpty {
                        InlineError(message: model.tunnel.error)
                    }
                    Button("Reconnect") { model.start() }
                    Button("Forget tailnet device", role: .destructive) {
                        model.forgetTunnel()
                    }
                } header: {
                    Text("Tunnel status")
                }

                Section {
                    TextField("Sign-in link", text: $signInLink, prompt: Text("https://…/_pi-roam/sign-in/…"))
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                    HStack {
                        PasteButton(payloadType: String.self) { strings in
                            if let text = strings.first {
                                signInLink = text.trimmingCharacters(in: .whitespacesAndNewlines)
                                linkError = ""
                            }
                        }
                        Spacer()
                        Button("Sign In") {
                            linkError = model.submitSignInLink(signInLink) ?? ""
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(signInLink.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                    if !linkError.isEmpty {
                        InlineError(message: linkError)
                    }
                } header: {
                    Text("Sign in")
                } footer: {
                    Text("Paste a link from Pi Roam (Settings, Sign-ins and security, Sign in another device).\nPi Roam \(appVersion)")
                }

                if !model.errorMessage.isEmpty {
                    Section {
                        InlineError(message: model.errorMessage)
                    }
                }
            }
            .navigationTitle("Settings")
            .navigationBarTitleDisplayMode(.inline)
            .scrollDismissesKeyboard(.interactively)
            .tint(Color("AccentColor"))
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        linkError = ""
                        if model.saveAndReconnect(
                            address: address,
                            port: port,
                            embedded: embedded,
                            localPort: localPort,
                            deviceName: deviceName
                        ) {
                            dismiss()
                        }
                    }
                    .fontWeight(.semibold)
                }
            }
            .onAppear {
                address = URL(string: model.config.serverUrl)?.host ?? ""
                port = String(URL(string: model.config.serverUrl)?.port ?? 48444)
                embedded = model.config.useEmbeddedTailnet
                deviceName = model.config.deviceName
                localPort = String(model.config.localPort)
                showingAdvanced = !model.config.deviceName.isEmpty || model.config.localPort != 7832
            }
        }
    }
}
