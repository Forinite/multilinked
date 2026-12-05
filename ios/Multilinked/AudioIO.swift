import Foundation
import AVFoundation

/// Microphone capture and speaker playback, both at 8 kHz mono like the Android app.
/// Capture hands out 480-sample (60 ms) frames of 16-bit samples.
/// Playback takes 480 float samples per frame and starts after a 3-frame cushion.
final class AudioIO {
    static let sampleRate: Double = 8000
    static let frameSamples = 480

    private let capEngine = AVAudioEngine()
    private let playEngine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private let playFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 8000, channels: 1, interleaved: false)!
    private var playAttached = false
    private var playStarted = false
    private var queued = 0
    private var scheduled = 0
    private var generation = 0
    private var capturing = false
    private var pending: [Int16] = []          // only touched on the audio tap thread

    // ---------- session + permission ----------

    static func configureSession() -> String? {
        let s = AVAudioSession.sharedInstance()
        do {
            try s.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker, .allowBluetooth])
            try s.setActive(true)
            return nil
        } catch {
            return error.localizedDescription
        }
    }

    static var micGranted: Bool { AVAudioSession.sharedInstance().recordPermission == .granted }

    static func requestMic(_ done: @escaping (Bool) -> Void) {
        AVAudioSession.sharedInstance().requestRecordPermission { granted in
            DispatchQueue.main.async { done(granted) }
        }
    }

    // ---------- capture (speaker) ----------

    func startCapture(onFrame: @escaping ([Int16]) -> Void) throws {
        if capturing { return }
        let input = capEngine.inputNode
        let inFormat = input.outputFormat(forBus: 0)
        guard inFormat.sampleRate > 0,
              let outFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: AudioIO.sampleRate, channels: 1, interleaved: true),
              let converter = AVAudioConverter(from: inFormat, to: outFormat) else {
            throw NSError(domain: "Multilinked", code: 1, userInfo: [NSLocalizedDescriptionKey: "microphone format not available"])
        }
        pending.removeAll()
        input.installTap(onBus: 0, bufferSize: 4096, format: inFormat) { [weak self] buf, _ in
            guard let self = self else { return }
            let ratio = outFormat.sampleRate / inFormat.sampleRate
            let cap = AVAudioFrameCount(Double(buf.frameLength) * ratio) + 64
            guard let out = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: cap) else { return }
            var consumed = false
            var err: NSError?
            let status = converter.convert(to: out, error: &err) { _, outStatus in
                if consumed { outStatus.pointee = .noDataNow; return nil }
                consumed = true
                outStatus.pointee = .haveData
                return buf
            }
            if status == .error || out.frameLength == 0 { return }
            guard let ch = out.int16ChannelData else { return }
            let p = ch[0]
            for i in 0..<Int(out.frameLength) { self.pending.append(p[i]) }
            while self.pending.count >= AudioIO.frameSamples {
                let frame = Array(self.pending.prefix(AudioIO.frameSamples))
                self.pending.removeFirst(AudioIO.frameSamples)
                onFrame(frame)
            }
        }
        capEngine.prepare()
        try capEngine.start()
        capturing = true
    }

    func stopCapture() {
        if !capturing { return }
        capturing = false
        capEngine.inputNode.removeTap(onBus: 0)
        capEngine.stop()
    }

    // ---------- playback (listener) ----------

    func startPlayback() throws {
        if !playAttached {
            playEngine.attach(player)
            playEngine.connect(player, to: playEngine.mainMixerNode, format: playFormat)
            playAttached = true
        }
        if !playEngine.isRunning {
            playEngine.prepare()
            try playEngine.start()
        }
        playStarted = false
        queued = 0
        scheduled = 0
    }

    /// Returns false if the frame was dropped because too much audio is already waiting (caps the delay at ~0.7 s).
    @discardableResult
    func enqueue(_ samples: [Float]) -> Bool {
        guard playEngine.isRunning, scheduled < 12,
              let buf = AVAudioPCMBuffer(pcmFormat: playFormat, frameCapacity: AVAudioFrameCount(samples.count)) else { return false }
        buf.frameLength = AVAudioFrameCount(samples.count)
        let dst = buf.floatChannelData![0]
        for i in 0..<samples.count { dst[i] = samples[i] }
        scheduled += 1
        let gen = generation
        player.scheduleBuffer(buf) { [weak self] in
            DispatchQueue.main.async {
                guard let self = self, self.generation == gen else { return }
                self.scheduled = max(0, self.scheduled - 1)
            }
        }
        queued += 1
        if !playStarted && queued >= 3 {
            player.play()
            playStarted = true
        }
        return true
    }

    func stopPlayback() {
        generation += 1
        player.stop()
        playEngine.stop()
        playStarted = false
        queued = 0
        scheduled = 0
    }

    var bufferedFrames: Int { scheduled }
    var playing: Bool { playStarted }
}
