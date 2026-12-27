import Foundation
import PiRoamTsnet

private func takeCString(_ p: UnsafeMutablePointer<CChar>?) -> String {
    guard let p else { return "" }
    defer { PiRoamFree(p) }
    return String(cString: p)
}

private func startBridge(stateDir: String, hostname: String, upstream: String, port: Int) -> (proxy: String, error: String) {
    var proxy = ""
    stateDir.withCString { dir in
        hostname.withCString { host in
            upstream.withCString { up in
                let out = PiRoamStart(
                    UnsafeMutablePointer(mutating: dir),
                    UnsafeMutablePointer(mutating: host),
                    UnsafeMutablePointer(mutating: up),
                    Int32(port)
                )
                proxy = takeCString(out)
            }
        }
    }
    if proxy.isEmpty {
        return ("", takeCString(PiRoamLastError()))
    }
    return (proxy, "")
}

@MainActor
final class TunnelModel: ObservableObject {
    @Published var state = "NotStarted"
    @Published var authUrl = ""
    @Published var proxyUrl = ""
    @Published var error = ""

    private var generation = 0
    private var pollTask: Task<Void, Never>?
    // All Go bridge calls run in order on this queue: Start/Stop/Status each
    // take the bridge mutex, and calling them from the main thread can block.
    private let bridgeQueue = DispatchQueue(label: "xyz.actitud.piroammobile.bridge")

    var stateDir: String {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return base.appendingPathComponent("PiRoam/tsnet", isDirectory: true).path
    }

    private func readState() async -> String {
        await withCheckedContinuation { cont in
            bridgeQueue.async {
                cont.resume(returning: takeCString(PiRoamState()))
            }
        }
    }

    private func readLoginURL() async -> String {
        await withCheckedContinuation { cont in
            bridgeQueue.async {
                cont.resume(returning: takeCString(PiRoamLoginURL()))
            }
        }
    }

    private func excludeFromBackup() {
        var dir = URL(fileURLWithPath: stateDir, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? dir.setResourceValues(values)
    }

    func start(_ config: AppConfig, deviceName: String) {
        generation += 1
        let gen = generation
        state = "Starting"
        authUrl = ""
        proxyUrl = ""
        error = ""
        let dir = stateDir
        let upstream = config.serverUrl
        let port = config.localPort
        excludeFromBackup()
        pollTask?.cancel()
        pollTask = nil
        bridgeQueue.async { [weak self] in
            PiRoamStop()
            let result = startBridge(stateDir: dir, hostname: deviceName, upstream: upstream, port: port)
            Task { @MainActor [weak self] in
                guard let self, self.generation == gen else { return }
                if result.proxy.isEmpty {
                    self.state = "Error"
                    self.error = result.error.isEmpty ? "The tunnel helper failed" : result.error
                    return
                }
                self.proxyUrl = result.proxy
                self.poll(gen)
            }
        }
    }

    private func poll(_ gen: Int) {
        pollTask?.cancel()
        pollTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                guard let self, self.generation == gen else { return }
                let st = await self.readState()
                let login = await self.readLoginURL()
                guard self.generation == gen else { return }
                if st.hasPrefix("StatusError:") {
                    self.error = st
                } else {
                    self.state = st
                    self.error = ""
                }
                self.authUrl = login
            }
        }
    }

    func stop() {
        generation += 1
        pollTask?.cancel()
        pollTask = nil
        state = "NotStarted"
        authUrl = ""
        proxyUrl = ""
        error = ""
        bridgeQueue.async {
            PiRoamStop()
        }
    }

    func forget() {
        generation += 1
        pollTask?.cancel()
        pollTask = nil
        state = "NotStarted"
        authUrl = ""
        proxyUrl = ""
        error = ""
        let dir = stateDir
        bridgeQueue.async {
            PiRoamStop()
            dir.withCString { d in
                PiRoamSignOut(UnsafeMutablePointer(mutating: d))
            }
        }
    }
}
