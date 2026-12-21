#if os(iOS)
import AVFoundation
import Combine
import Foundation

public protocol NativeAudioDelegate: AnyObject {
    func onMicPcm16(_ pcm640: Data, captureSamples: UInt64)
    func onChunkPlayed(runId: String, turnId: String, chunkId: String)
    func onTurnPlaybackCompleted(runId: String, turnId: String)
    func onTurnPlaybackStopped(runId: String, turnId: String, playedAudioMs: Int, reason: String)
    func onAudioRouteChanged(label: String, isBluetooth: Bool)
}

/// Full-duplex iOS Audio Engine with AirPods/Bluetooth HFP support, VoiceProcessingIO hardware AEC,
/// 16kHz PCM16 capture, and exact speaker-completion playback acknowledgements.
public final class NativeAudioEngine: ObservableObject {
    public weak var delegate: NativeAudioDelegate?

    @Published public private(set) var inputLevel: Float = 0
    @Published public private(set) var outputLevel: Float = 0
    @Published public private(set) var routeLabel: String = "扬声器"
    @Published public private(set) var isBluetoothRoute: Bool = false
    @Published public var isMuted: Bool = false {
        didSet { if isMuted { inputLevel = 0 } }
    }

    private let engine = AVAudioEngine()
    private let playerNode = AVAudioPlayerNode()
    private var converter: AVAudioConverter?
    private let targetInputFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true)!
    private var playbackFormat: AVAudioFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 48000, channels: 1, interleaved: false)!

    private var running = false
    private var forceSpeaker = false
    private var pcmAccum = Data()
    private var totalCaptureSamples: UInt64 = 0
    private let lock = NSLock()

    private struct ActiveChunk {
        let id: UUID
        let runId: String
        let turnId: String
        let chunkId: String
        let requireAck: Bool
        let scheduledAt: Date
        var completed: Bool = false
        var stopped: Bool = false
    }

    private var activeChunks: [ActiveChunk] = []
    private var doneTurnKeys = Set<String>()
    private var routeObserver: NSObjectProtocol?

    public init() {}

    public func getCaptureSamples() -> UInt64 {
        lock.lock()
        defer { lock.unlock() }
        return totalCaptureSamples
    }

    public func start(outputSampleRate: Int = 48000) throws {
        stop()
        let session = AVAudioSession.sharedInstance()
        try session.setCategory(
            .playAndRecord,
            mode: .voiceChat,
            options: [.allowBluetooth, .allowBluetoothA2DP, .defaultToSpeaker]
        )
        try session.setPreferredSampleRate(48000)
        try session.setPreferredIOBufferDuration(0.02)
        try session.setActive(true)

        forceSpeaker = false
        observeRouteChanges()
        refreshCurrentRoute()

        let sr = Double(outputSampleRate > 0 ? outputSampleRate : 48000)
        playbackFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: sr, channels: 1, interleaved: false)!

        let inputNode = engine.inputNode
        try? inputNode.setVoiceProcessingEnabled(true)

        if !engine.attachedNodes.contains(playerNode) {
            engine.attach(playerNode)
        }
        engine.connect(playerNode, to: engine.mainMixerNode, format: playbackFormat)

        let hwFormat = inputNode.outputFormat(forBus: 0)
        converter = AVAudioConverter(from: hwFormat, to: targetInputFormat)

        lock.lock()
        totalCaptureSamples = 0
        pcmAccum.removeAll(keepingCapacity: true)
        activeChunks.removeAll()
        doneTurnKeys.removeAll()
        lock.unlock()

        inputNode.removeTap(onBus: 0)
        inputNode.installTap(onBus: 0, bufferSize: 960, format: hwFormat) { [weak self] buffer, _ in
            self?.processMicBuffer(buffer)
        }

        engine.prepare()
        try engine.start()
        playerNode.play()
        running = true
    }

    public func toggleSpeakerBluetooth() {
        let session = AVAudioSession.sharedInstance()
        forceSpeaker.toggle()
        do {
            if forceSpeaker {
                try session.overrideOutputAudioPort(.speaker)
            } else {
                try session.overrideOutputAudioPort(.none)
            }
        } catch {}
        refreshCurrentRoute()
    }

    private func observeRouteChanges() {
        routeObserver = NotificationCenter.default.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.refreshCurrentRoute()
        }
    }

    private func refreshCurrentRoute() {
        let outputs = AVAudioSession.sharedInstance().currentRoute.outputs
        let btTypes: Set<AVAudioSession.Port> = [.bluetoothHFP, .bluetoothA2DP, .bluetoothLE]
        let btPort = outputs.first { btTypes.contains($0.portType) }
        let isBt = (btPort != nil)
        let label: String
        if let bt = btPort {
            label = "蓝牙·\(bt.portName)"
        } else if outputs.contains(where: { $0.portType == .headphones || $0.portType == .usbAudio }) {
            label = "有线耳机"
        } else if outputs.contains(where: { $0.portType == .builtInReceiver }) {
            label = "手机听筒"
        } else {
            label = "扬声器"
        }
        DispatchQueue.main.async {
            self.isBluetoothRoute = isBt
            self.routeLabel = label
            self.delegate?.onAudioRouteChanged(label: label, isBluetooth: isBt)
        }
    }

    private func processMicBuffer(_ buffer: AVAudioPCMBuffer) {
        guard running, let conv = converter else { return }
        let ratio = 16000.0 / buffer.format.sampleRate
        let outFrames = AVAudioFrameCount(max(1, Int(ceil(Double(buffer.frameLength) * ratio)) + 16))
        guard let outBuf = AVAudioPCMBuffer(pcmFormat: targetInputFormat, frameCapacity: outFrames) else { return }

        var provided = false
        var err: NSError?
        conv.convert(to: outBuf, error: &err) { _, outStatus in
            if provided {
                outStatus.pointee = .noDataNow
                return nil
            }
            provided = true
            outStatus.pointee = .haveData
            return buffer
        }
        guard err == nil, outBuf.frameLength > 0, let ch = outBuf.int16ChannelData else { return }
        let byteCount = Int(outBuf.frameLength) * 2
        let chunkData = isMuted ? Data(count: byteCount) : Data(bytes: ch[0], count: byteCount)

        let rms = isMuted ? 0 : PcmResampler.computeRms(chunkData)
        DispatchQueue.main.async { self.inputLevel = rms }

        lock.lock()
        pcmAccum.append(chunkData)
        var toSend: [(Data, UInt64)] = []
        while pcmAccum.count >= 640 {
            let slice = pcmAccum.subdata(in: 0..<640)
            pcmAccum.removeSubrange(0..<640)
            totalCaptureSamples += 320
            toSend.append((slice, totalCaptureSamples))
        }
        lock.unlock()

        for (pkt, samples) in toSend {
            delegate?.onMicPcm16(pkt, captureSamples: samples)
        }
    }

    public func enqueuePcm16(_ pcm: Data, sampleRate: Int, runId: String, turnId: String, chunkId: String, requireAck: Bool) {
        guard running, !pcm.isEmpty else {
            if requireAck { delegate?.onChunkPlayed(runId: runId, turnId: turnId, chunkId: chunkId) }
            return
        }
        let targetSr = Int(playbackFormat.sampleRate)
        let alignedPcm = (sampleRate == targetSr) ? pcm : PcmResampler.resampleMonoPcm16(pcm, from: sampleRate, to: targetSr)
        let numSamples = alignedPcm.count / 2
        guard numSamples > 0,
              let buf = AVAudioPCMBuffer(pcmFormat: playbackFormat, frameCapacity: AVAudioFrameCount(numSamples)),
              let dst = buf.floatChannelData?[0] else { return }
        buf.frameLength = AVAudioFrameCount(numSamples)

        alignedPcm.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            for i in 0..<numSamples {
                let u = UInt16(base[i * 2]) | (UInt16(base[i * 2 + 1]) << 8)
                dst[i] = Float(Int16(bitPattern: u)) / 32768.0
            }
        }

        let rms = PcmResampler.computeRms(alignedPcm)
        DispatchQueue.main.async { self.outputLevel = rms }

        let entryId = UUID()
        lock.lock()
        activeChunks.append(ActiveChunk(id: entryId, runId: runId, turnId: turnId, chunkId: chunkId, requireAck: requireAck, scheduledAt: Date()))
        lock.unlock()

        if !playerNode.isPlaying { playerNode.play() }
        playerNode.scheduleBuffer(buf, completionCallbackType: .dataPlayedBack) { [weak self] _ in
            self?.handleChunkCompleted(entryId: entryId)
        }
    }

    private func handleChunkCompleted(entryId: UUID) {
        var finished: ActiveChunk?
        var turnDrained = false

        lock.lock()
        if let idx = activeChunks.firstIndex(where: { $0.id == entryId }) {
            let item = activeChunks.remove(at: idx)
            if !item.stopped {
                finished = item
                let key = "\(item.runId)|\(item.turnId)"
                if doneTurnKeys.contains(key) && !activeChunks.contains(where: { $0.runId == item.runId && $0.turnId == item.turnId }) {
                    doneTurnKeys.remove(key)
                    turnDrained = true
                }
            }
        }
        let empty = activeChunks.isEmpty
        lock.unlock()

        if empty {
            DispatchQueue.main.async { self.outputLevel = 0 }
        }
        if let item = finished {
            if item.requireAck && !item.chunkId.isEmpty {
                delegate?.onChunkPlayed(runId: item.runId, turnId: item.turnId, chunkId: item.chunkId)
            }
            if turnDrained && item.requireAck {
                delegate?.onTurnPlaybackCompleted(runId: item.runId, turnId: item.turnId)
            }
        }
    }

    public func markAudioDone(runId: String, turnId: String, requireAck: Bool) {
        let key = "\(runId)|\(turnId)"
        var drainedNow = false
        lock.lock()
        let hasRemaining = activeChunks.contains { $0.runId == runId && $0.turnId == turnId }
        if hasRemaining {
            doneTurnKeys.insert(key)
        } else {
            drainedNow = true
        }
        lock.unlock()
        if drainedNow && requireAck {
            delegate?.onTurnPlaybackCompleted(runId: runId, turnId: turnId)
        }
    }

    public func stopPlayback(runId: String?, turnId: String?, reason: String, emitAck: Bool) {
        var playedMs = 0
        var ackRun = runId ?? ""
        var ackTurn = turnId ?? ackRun

        lock.lock()
        if let head = activeChunks.first {
            if ackRun.isEmpty { ackRun = head.runId }
            if ackTurn.isEmpty { ackTurn = head.turnId }
            playedMs = max(0, Int(Date().timeIntervalSince(head.scheduledAt) * 1000))
        }
        for i in activeChunks.indices { activeChunks[i].stopped = true }
        activeChunks.removeAll()
        doneTurnKeys.removeAll()
        lock.unlock()

        playerNode.stop()
        if running { playerNode.play() }
        DispatchQueue.main.async { self.outputLevel = 0 }

        if emitAck && !ackRun.isEmpty {
            delegate?.onTurnPlaybackStopped(runId: ackRun, turnId: ackTurn, playedAudioMs: playedMs, reason: reason)
        }
    }

    public func stop() {
        running = false
        if let obs = routeObserver {
            NotificationCenter.default.removeObserver(obs)
            routeObserver = nil
        }
        engine.inputNode.removeTap(onBus: 0)
        playerNode.stop()
        engine.stop()
        lock.lock()
        activeChunks.removeAll()
        doneTurnKeys.removeAll()
        pcmAccum.removeAll()
        lock.unlock()
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
        DispatchQueue.main.async {
            self.inputLevel = 0
            self.outputLevel = 0
        }
    }
}
#endif
