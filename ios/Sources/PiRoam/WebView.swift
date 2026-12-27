import SwiftUI
import UIKit
import WebKit

struct WebView: UIViewRepresentable {
    let url: URL
    let serverOrigin: String?
    let embedded: Bool
    let loopbackOrigin: String
    let reloadKey: Int
    let onLoad: (String?) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(self)
    }

    func makeUIView(context: Context) -> WKWebView {
        let config = WKWebViewConfiguration()
        config.userContentController.addUserScript(
            WKUserScript(source: LinkGuard.script, injectionTime: .atDocumentStart, forMainFrameOnly: true)
        )
        config.userContentController.add(context.coordinator, name: "openExternal")
        let web = WKWebView(frame: .zero, configuration: config)
        web.navigationDelegate = context.coordinator
        web.uiDelegate = context.coordinator
        web.allowsBackForwardNavigationGestures = true
        web.load(URLRequest(url: url))
        context.coordinator.loaded = url
        context.coordinator.loadedKey = reloadKey
        return web
    }

    func updateUIView(_ web: WKWebView, context: Context) {
        context.coordinator.parent = self
        if context.coordinator.loaded != url {
            context.coordinator.loaded = url
            context.coordinator.loadedKey = reloadKey
            web.load(URLRequest(url: url))
        } else if context.coordinator.loadedKey != reloadKey {
            context.coordinator.loadedKey = reloadKey
            web.reload()
        }
    }

    @MainActor
    final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler, WKDownloadDelegate {
        var parent: WebView
        var loaded: URL?
        var loadedKey = 0
        var lastDownloadName = "download"

        init(_ parent: WebView) {
            self.parent = parent
        }

        private var allowedOrigin: String? {
            parent.embedded ? parent.loopbackOrigin : parent.serverOrigin
        }

        private func openExternal(_ url: URL) {
            let scheme = url.scheme?.lowercased() ?? ""
            guard ["http", "https", "mailto", "tel"].contains(scheme) else { return }
            UIApplication.shared.open(url)
        }

        private func loopbackURL(from url: URL) -> URL? {
            guard let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
            var path = comps.percentEncodedPath
            if path.isEmpty { path = "/" }
            var out = parent.loopbackOrigin + path
            if let q = comps.percentEncodedQuery { out += "?" + q }
            if let f = comps.percentEncodedFragment { out += "#" + f }
            return URL(string: out)
        }

        private func route(_ url: URL, in webView: WKWebView) {
            let scheme = url.scheme?.lowercased() ?? ""
            if scheme == "about" || scheme == "blob" || scheme == "data" { return }
            if scheme == "mailto" || scheme == "tel" {
                openExternal(url)
                return
            }
            guard scheme == "http" || scheme == "https" else { return }
            let target = originOf(url)
            if target == allowedOrigin {
                if url != webView.url {
                    webView.load(URLRequest(url: url))
                }
                return
            }
            if parent.embedded, let server = parent.serverOrigin, target == server {
                if let local = loopbackURL(from: url) {
                    webView.load(URLRequest(url: local))
                }
                return
            }
            openExternal(url)
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationAction: WKNavigationAction
        ) async -> WKNavigationActionPolicy {
            guard let url = navigationAction.request.url else { return .cancel }
            if navigationAction.shouldPerformDownload { return .download }
            let scheme = url.scheme?.lowercased() ?? ""
            if scheme == "about" || scheme == "blob" || scheme == "data" {
                return .allow
            }
            // Subframes stay inside the app; never open Safari for an embed.
            if let frame = navigationAction.targetFrame, !frame.isMainFrame {
                return (scheme == "http" || scheme == "https") ? .allow : .cancel
            }
            if scheme == "mailto" || scheme == "tel" {
                openExternal(url)
                return .cancel
            }
            guard scheme == "http" || scheme == "https" else { return .cancel }
            let target = originOf(url)
            if target == allowedOrigin {
                return .allow
            }
            if parent.embedded, let server = parent.serverOrigin, target == server {
                if let local = loopbackURL(from: url) {
                    webView.load(URLRequest(url: local))
                }
                return .cancel
            }
            openExternal(url)
            return .cancel
        }

        func webView(
            _ webView: WKWebView,
            createWebViewWith configuration: WKWebViewConfiguration,
            for navigationAction: WKNavigationAction,
            windowFeatures: WKWindowFeatures
        ) -> WKWebView? {
            if let url = navigationAction.request.url {
                route(url, in: webView)
            }
            return nil
        }

        func webView(
            _ webView: WKWebView,
            decidePolicyFor navigationResponse: WKNavigationResponse
        ) async -> WKNavigationResponsePolicy {
            if !navigationResponse.canShowMIMEType { return .download }
            if let http = navigationResponse.response as? HTTPURLResponse,
               let disposition = http.value(forHTTPHeaderField: "Content-Disposition"),
               disposition.lowercased().contains("attachment") {
                return .download
            }
            return .allow
        }

        func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
            download.delegate = self
        }

        func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
            download.delegate = self
        }

        func download(
            _ download: WKDownload,
            decideDestinationUsing response: URLResponse,
            suggestedFilename: String,
            completionHandler: @escaping @MainActor (URL?) -> Void
        ) {
            let base = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            let dir = base.appendingPathComponent("PiRoamDownloads", isDirectory: true)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            var name = suggestedFilename.isEmpty ? "download" : suggestedFilename
            name = name.replacingOccurrences(of: "/", with: "_")
            lastDownloadName = name
            var target = dir.appendingPathComponent(name)
            var index = 1
            while FileManager.default.fileExists(atPath: target.path) {
                let ext = target.pathExtension
                let stem = target.deletingPathExtension().lastPathComponent
                target = dir.appendingPathComponent(ext.isEmpty ? "\(stem)-\(index)" : "\(stem)-\(index).\(ext)")
                index += 1
            }
            completionHandler(target)
        }

        func downloadDidFinish(_ download: WKDownload) {
            let alert = UIAlertController(
                title: "Download saved",
                message: "\(lastDownloadName) is in Files, under Pi Roam/PiRoamDownloads.",
                preferredStyle: .alert
            )
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            topViewController()?.present(alert, animated: true)
        }

        func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
            let alert = UIAlertController(
                title: "Download failed",
                message: error.localizedDescription,
                preferredStyle: .alert
            )
            alert.addAction(UIAlertAction(title: "OK", style: .default))
            topViewController()?.present(alert, animated: true)
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            parent.onLoad(nil)
        }

        func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
            parent.onLoad(error.localizedDescription)
        }

        func webView(
            _ webView: WKWebView,
            didFailProvisionalNavigation navigation: WKNavigation!,
            withError error: Error
        ) {
            parent.onLoad(error.localizedDescription)
        }

        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            webView.reload()
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            guard message.name == "openExternal",
                  message.frameInfo.isMainFrame,
                  let raw = message.body as? String,
                  let url = URL(string: raw),
                  let scheme = url.scheme?.lowercased(),
                  scheme == "mailto" || scheme == "tel"
            else { return }
            openExternal(url)
        }

        private func topViewController() -> UIViewController? {
            let scene = UIApplication.shared.connectedScenes
                .compactMap { $0 as? UIWindowScene }
                .first { $0.activationState == .foregroundActive }
                ?? UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
            return scene?.windows.first(where: { $0.isKeyWindow })?.rootViewController
                ?? scene?.windows.first?.rootViewController
        }

        func webView(
            _ webView: WKWebView,
            runJavaScriptAlertPanelWithMessage message: String,
            initiatedByFrame frame: WKFrameInfo,
            completionHandler: @escaping @MainActor () -> Void
        ) {
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in completionHandler() })
            if let vc = topViewController() {
                vc.present(alert, animated: true)
            } else {
                completionHandler()
            }
        }

        func webView(
            _ webView: WKWebView,
            runJavaScriptConfirmPanelWithMessage message: String,
            initiatedByFrame frame: WKFrameInfo,
            completionHandler: @escaping @MainActor (Bool) -> Void
        ) {
            let alert = UIAlertController(title: nil, message: message, preferredStyle: .alert)
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completionHandler(false) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in completionHandler(true) })
            if let vc = topViewController() {
                vc.present(alert, animated: true)
            } else {
                completionHandler(false)
            }
        }

        func webView(
            _ webView: WKWebView,
            runJavaScriptTextInputPanelWithPrompt prompt: String,
            defaultText: String?,
            initiatedByFrame frame: WKFrameInfo,
            completionHandler: @escaping @MainActor (String?) -> Void
        ) {
            let alert = UIAlertController(title: nil, message: prompt, preferredStyle: .alert)
            alert.addTextField { field in
                field.text = defaultText
            }
            alert.addAction(UIAlertAction(title: "Cancel", style: .cancel) { _ in completionHandler(nil) })
            alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in
                completionHandler(alert.textFields?.first?.text)
            })
            if let vc = topViewController() {
                vc.present(alert, animated: true)
            } else {
                completionHandler(nil)
            }
        }
    }
}
