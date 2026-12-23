#if os(iOS)
import SwiftUI
import UIKit
import WebKit

/// Offline WKWebView host for OmniLive v3.0.0 Interactive Stage Board
/// (Markdown + KaTeX LaTeX math + Mermaid diagrams + DOMPurify sanitizer).
public struct StageBoardSheet: View {
    public let state: StageBoardState
    public let onCopyMarkdown: (String) -> Void
    public let onMinimize: () -> Void
    public let onClose: () -> Void

    public var body: some View {
        NavigationStack {
            ZStack {
                Color(red: 0.027, green: 0.043, blue: 0.078).ignoresSafeArea()
                StageBoardWebView(state: state, onCopyCode: onCopyMarkdown)
            }
            .navigationTitle(state.title.isEmpty ? "AI 实时交互白板" : state.title)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarLeading) {
                    Button("收起") { onMinimize() }
                        .foregroundColor(.yellow)
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button("复制 MD") { onCopyMarkdown(state.markdown) }
                        .foregroundColor(.mint)
                    Button("关闭") { onClose() }
                        .foregroundColor(.pink)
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
        wv.backgroundColor = UIColor(red: 0.027, green: 0.043, blue: 0.078, alpha: 1)
        wv.scrollView.backgroundColor = wv.backgroundColor
        wv.navigationDelegate = context.coordinator
        context.coordinator.webView = wv

        if let folderUrl = Bundle.main.url(forResource: "stage-board", withExtension: nil) {
            let indexUrl = folderUrl.appendingPathComponent("index.html")
            wv.loadFileURL(indexUrl, allowingReadAccessTo: folderUrl)
        } else if let indexUrl = Bundle.main.url(forResource: "index", withExtension: "html", subdirectory: "stage-board") {
            wv.loadFileURL(indexUrl, allowingReadAccessTo: indexUrl.deletingLastPathComponent())
        } else {
            let fallback = "<html><body style='background:#070B14;color:#F1F5F9;font-family:-apple-system;padding:20px;'><h3>\(state.title)</h3><pre style='white-space:pre-wrap;'>\(state.markdown)</pre></body></html>"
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
