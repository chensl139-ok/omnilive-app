#if os(iOS)
import SwiftUI
import UIKit
import WebKit

/// Obsidian Titanium Offline Interactive Stage Board (v3.1.0).
public struct StageBoardSheet: View {
    public let state: StageBoardState
    public let onCopyMarkdown: (String) -> Void
    public let onMinimize: () -> Void
    public let onClose: () -> Void

    public var body: some View {
        NavigationStack {
            ZStack {
                Color(hex: 0x050811).ignoresSafeArea()
                StageBoardWebView(state: state, onCopyCode: onCopyMarkdown)
            }
            .navigationTitle(state.title.isEmpty ? "AI 交互白板" : state.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarLeading) {
                    Button("收起") { onMinimize() }
                        .foregroundColor(OmniTheme.sapphire)
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button("复制") { onCopyMarkdown(state.markdown) }
                        .foregroundColor(OmniTheme.goldChampagne)
                    Button("关闭") { onClose() }
                        .foregroundColor(OmniTheme.crimson)
                }
            }
        }
        .preferredColorScheme(.dark)
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }
}

private struct StageBoardWebView: UIViewRepresentable {
    let state: StageBoardState
    let onCopyCode: (String) -> Void

    func makeCoordinator() -> Coordinator {
        Coordinator(onCopyCode: onCopyCode)
    }

    func makeUIView(context: Context) -> WKWebView {
        let cfg = WKWebViewConfiguration()
        cfg.userContentController.add(context.coordinator, name: "omniBoard")
        let wv = WKWebView(frame: .zero, configuration: cfg)
        wv.isOpaque = false
        wv.backgroundColor = UIColor(red: 0.02, green: 0.031, blue: 0.067, alpha: 1)
        wv.scrollView.backgroundColor = wv.backgroundColor
        wv.navigationDelegate = context.coordinator
        context.coordinator.webView = wv

        if let folderUrl = Bundle.main.url(forResource: "stage-board", withExtension: nil) {
            let indexUrl = folderUrl.appendingPathComponent("index.html")
            wv.loadFileURL(indexUrl, allowingReadAccessTo: folderUrl)
        } else if let indexUrl = Bundle.main.url(forResource: "index", withExtension: "html", subdirectory: "stage-board") {
            wv.loadFileURL(indexUrl, allowingReadAccessTo: indexUrl.deletingLastPathComponent())
        } else {
            let fallback = "<html><body style='background:#050811;color:#F8FAFC;font-family:-apple-system;padding:20px;'><h3>\(state.title)</h3><pre style='white-space:pre-wrap;'>\(state.markdown)</pre></body></html>"
            wv.loadHTMLString(fallback, baseURL: nil)
        }
        context.coordinator.push(state: state)
        return wv
    }

    func updateUIView(_ uiView: WKWebView, context: Context) {
        context.coordinator.push(state: state)
    }

    final class Coordinator: NSObject, WKNavigationDelegate, WKScriptMessageHandler {
        weak var webView: WKWebView?
        private var pageLoaded = false
        private var pendingState: StageBoardState?
        private var lastRenderedStamp: Int64 = -1
        private let onCopyCode: (String) -> Void

        init(onCopyCode: @escaping (String) -> Void) {
            self.onCopyCode = onCopyCode
        }

        func push(state: StageBoardState) {
            guard state.updatedAtMs != lastRenderedStamp || !pageLoaded else { return }
            pendingState = state
            if pageLoaded {
                evalRender(state)
            }
        }

        func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
            pageLoaded = true
            if let s = pendingState {
                evalRender(s)
            }
        }

        func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
            if let body = message.body as? [String: Any],
               (body["action"] as? String) == "copy",
               let txt = body["text"] as? String {
                onCopyCode(txt)
            }
        }

        private func evalRender(_ s: StageBoardState) {
            guard let wv = webView else { return }
            let payload: [String: Any] = [
                "title": s.title,
                "markdown": s.markdown,
                "append": false,
                "mode": s.mode
            ]
            guard let data = try? JSONSerialization.data(withJSONObject: payload),
                  let jsonStr = String(data: data, encoding: .utf8) else { return }
            lastRenderedStamp = s.updatedAtMs
            wv.evaluateJavaScript("window.StageBoard && window.StageBoard.render(\(jsonStr));", completionHandler: nil)
        }
    }
}
#endif
