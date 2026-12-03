import AVFoundation
import Foundation
import SwiftUI
import UIKit
import shared

/// Renders Libretro software video frames into a `UIView` layer with aspect-fit scaling.
final class RetroVideoView: UIView {
    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        contentMode = .scaleAspectFit
        layer.contentsGravity = .resizeAspect
        layer.magnificationFilter = .nearest
        layer.minificationFilter = .linear
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func display(image: CGImage) {
        layer.contents = image
    }
}

struct RetroVideoSurface: UIViewRepresentable {
    let runner: LibretroCoreRunner

    func makeUIView(context: Context) -> RetroVideoView {
        let view = RetroVideoView()
        runner.attachVideoView(view)
        return view
    }

    func updateUIView(_ uiView: RetroVideoView, context: Context) {
        runner.attachVideoView(uiView)
    }
}

/// Manages a running Libretro core instance: video frames, AVAudioEngine output,
/// 60Hz CADisplayLink pacing, RetroPad input, and SRAM/save-state persistence.
final class LibretroCoreRunner: ObservableObject {
    @Published private(set) var statusMessage: String?
    @Published private(set) var isRunning = false

    private weak var videoView: RetroVideoView?
    private var displayLink: CADisplayLink?
    private let coreQueue = DispatchQueue(label: "com.nxredux.mobile.retro", qos: .userInteractive)
    private var frameInFlight = false
    private let frameLock = NSLock()

    private var audioEngine: AVAudioEngine?
    private var sourceNode: AVAudioSourceNode?
    private let audioLock = NSLock()
    private var audioRing = [Int16](repeating: 0, count: 65536) // 32768 stereo frames
    private var ringReadIdx = 0
    private var ringWriteIdx = 0
    private var ringCount = 0

    private var rgbaScratch = [UInt8]()
    private let colorSpace = CGColorSpaceCreateDeviceRGB()

    private var sramPath: String?
    private var statesDir: String?
    private var fileStem: String?
    private var inputProvider: ((NxButton) -> Bool)?

    func attachVideoView(_ view: RetroVideoView) {
        self.videoView = view
    }

    func start(
        request: IosGameLaunchRequest,
        inputProvider: @escaping (NxButton) -> Bool
    ) {
        stop()

        guard let corePath = request.coreFrameworkPath else {
            statusMessage = "Bundled core missing: \(request.coreFrameworkName)"
            return
        }
        guard FileManager.default.fileExists(atPath: request.romPath) else {
            statusMessage = "ROM not found locally: \(request.fileName)"
            return
        }

        self.inputProvider = inputProvider
        let stem = URL(fileURLWithPath: request.fileName).deletingPathExtension().lastPathComponent
        self.fileStem = stem
        self.statesDir = request.statesDir
        self.sramPath = "\(request.savesDir)/\(stem).srm"

        nx_retro_clear_options()
        for (key, value) in request.coreOptions {
            nx_retro_set_option(key, value)
        }

        let selfPtr = Unmanaged.passUnretained(self).toOpaque()
        var callbacks = nx_retro_callbacks_t(
            on_video: { data, width, height, pitch, pixelFormat, ctx in
                guard let ctx, let data else { return }
                let runner = Unmanaged<LibretroCoreRunner>.fromOpaque(ctx).takeUnretainedValue()
                runner.handleVideoFrame(data: data, width: Int(width), height: Int(height), pitch: Int(pitch), pixelFormat: pixelFormat)
            },
            on_audio_batch: { data, frames, ctx in
                guard let ctx, let data else { return frames }
                let runner = Unmanaged<LibretroCoreRunner>.fromOpaque(ctx).takeUnretainedValue()
                runner.pushAudio(data: data, frames: Int(frames))
                return frames
            },
            on_input_state: { port, device, _, id, ctx in
                guard let ctx, port == 0, device == UInt32(NX_RETRO_DEVICE_JOYPAD) else { return 0 }
                let runner = Unmanaged<LibretroCoreRunner>.fromOpaque(ctx).takeUnretainedValue()
                return runner.queryJoypad(id: id) ? 1 : 0
            },
            ctx: selfPtr
        )

        var fps: Double = 60.0
        var sampleRate: Double = 44100.0
        var errBuf = [CChar](repeating: 0, count: 512)

        let loaded = nx_retro_load(
            corePath,
            request.romPath,
            request.systemDir,
            request.savesDir,
            &callbacks,
            &fps,
            &sampleRate,
            &errBuf,
            errBuf.count
        )

        guard loaded else {
            let err = String(cString: errBuf)
            statusMessage = "Failed to start core: \(err)"
            return
        }

        if let sramPath {
            _ = nx_retro_load_sram(sramPath)
        }
        if let slot = request.resumeSlot {
            let statePath = "\(request.statesDir)/\(stem).state\(slot.intValue)"
            _ = nx_retro_load_state(statePath)
        }

        startAudio(sampleRate: sampleRate)
        startDisplayLink(fps: fps)
        statusMessage = nil
        isRunning = true
    }

    func stop() {
        displayLink?.invalidate()
        displayLink = nil

        stopAudio()

        coreQueue.sync {
            if let sramPath = self.sramPath {
                _ = nx_retro_save_sram(sramPath)
            }
            nx_retro_unload()
        }

        isRunning = false
        sramPath = nil
        statesDir = nil
        fileStem = nil
        inputProvider = nil
    }

    func saveState(slot: Int) -> Bool {
        guard isRunning, let statesDir, let fileStem else { return false }
        let path = "\(statesDir)/\(fileStem).state\(slot)"
        return coreQueue.sync { nx_retro_save_state(path) }
    }

    func loadState(slot: Int) -> Bool {
        guard isRunning, let statesDir, let fileStem else { return false }
        let path = "\(statesDir)/\(fileStem).state\(slot)"
        return coreQueue.sync { nx_retro_load_state(path) }
    }

    // MARK: - Frame loop

    private func startDisplayLink(fps: Double) {
        let clamped = Float(max(30.0, min(60.0, fps)))
        let link = CADisplayLink(target: self, selector: #selector(onDisplayTick))
        if #available(iOS 15.0, *) {
            link.preferredFrameRateRange = CAFrameRateRange(minimum: clamped, maximum: clamped, preferred: clamped)
        } else {
            link.preferredFramesPerSecond = Int(clamped.rounded())
        }
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    @objc private func onDisplayTick() {
        frameLock.lock()
        if frameInFlight {
            frameLock.unlock()
            return
        }
        frameInFlight = true
        frameLock.unlock()

        coreQueue.async { [weak self] in
            nx_retro_run()
            guard let self else { return }
            self.frameLock.lock()
            self.frameInFlight = false
            self.frameLock.unlock()
        }
    }

    // MARK: - Video

    private func handleVideoFrame(data: UnsafeRawPointer, width: Int, height: Int, pitch: Int, pixelFormat: Int32) {
        guard width > 0, height > 0 else { return }
        let byteCount = width * height * 4
        if rgbaScratch.count < byteCount {
            rgbaScratch = [UInt8](repeating: 0, count: byteCount)
        }

        rgbaScratch.withUnsafeMutableBytes { dstRaw in
            guard let dstBase = dstRaw.baseAddress else { return }
            if pixelFormat == NX_PIXEL_XRGB8888 {
                let rowBytes = width * 4
                for y in 0..<height {
                    memcpy(dstBase + y * rowBytes, data + y * pitch, rowBytes)
                }
            } else if pixelFormat == NX_PIXEL_RGB565 {
                let dst32 = dstBase.assumingMemoryBound(to: UInt32.self)
                for y in 0..<height {
                    let srcRow = (data + y * pitch).assumingMemoryBound(to: UInt16.self)
                    let dstRow = dst32 + y * width
                    for x in 0..<width {
                        let px = UInt32(srcRow[x])
                        let r = ((px >> 11) & 0x1F) * 255 / 31
                        let g = ((px >> 5) & 0x3F) * 255 / 63
                        let b = (px & 0x1F) * 255 / 31
                        dstRow[x] = 0xFF00_0000 | (r << 16) | (g << 8) | b
                    }
                }
            } else {
                // 0RGB1555
                let dst32 = dstBase.assumingMemoryBound(to: UInt32.self)
                for y in 0..<height {
                    let srcRow = (data + y * pitch).assumingMemoryBound(to: UInt16.self)
                    let dstRow = dst32 + y * width
                    for x in 0..<width {
                        let px = UInt32(srcRow[x])
                        let r = ((px >> 10) & 0x1F) * 255 / 31
                        let g = ((px >> 5) & 0x1F) * 255 / 31
                        let b = (px & 0x1F) * 255 / 31
                        dstRow[x] = 0xFF00_0000 | (r << 16) | (g << 8) | b
                    }
                }
            }
        }

        let frameData = Data(bytes: rgbaScratch, count: byteCount)
        guard let provider = CGDataProvider(data: frameData as CFData) else { return }
        let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue | CGImageAlphaInfo.noneSkipFirst.rawValue
        guard let cgImage = CGImage(
            width: width,
            height: height,
            bitsPerComponent: 8,
            bitsPerPixel: 32,
            bytesPerRow: width * 4,
            space: colorSpace,
            bitmapInfo: CGBitmapInfo(rawValue: bitmapInfo),
            provider: provider,
            decode: nil,
            shouldInterpolate: false,
            intent: .defaultIntent
        ) else { return }

        DispatchQueue.main.async { [weak self] in
            self?.videoView?.display(image: cgImage)
        }
    }

    // MARK: - Audio

    private func startAudio(sampleRate: Double) {
        audioLock.lock()
        ringReadIdx = 0
        ringWriteIdx = 0
        ringCount = 0
        audioLock.unlock()

        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
        try? session.setActive(true)

        let engine = AVAudioEngine()
        guard let format = AVAudioFormat(
            commonFormat: .pcmFormatFloat32,
            sampleRate: sampleRate,
            channels: 2,
            interleaved: false
        ) else { return }

        let node = AVAudioSourceNode(format: format) { [weak self] _, _, frameCount, audioBufferList -> OSStatus in
            guard let self else { return noErr }
            let abl = UnsafeMutableAudioBufferListPointer(audioBufferList)
            let leftBuf = abl[0].mData?.assumingMemoryBound(to: Float.self)
            let rightBuf = abl.count > 1 ? abl[1].mData?.assumingMemoryBound(to: Float.self) : leftBuf
            let needed = Int(frameCount)

            self.audioLock.lock()
            let availFrames = min(needed, self.ringCount / 2)
            let cap = self.audioRing.count
            for i in 0..<availFrames {
                let l = Float(self.audioRing[self.ringReadIdx]) / 32768.0
                let r = Float(self.audioRing[(self.ringReadIdx + 1) % cap]) / 32768.0
                self.ringReadIdx = (self.ringReadIdx + 2) % cap
                leftBuf?[i] = l
                rightBuf?[i] = r
            }
            self.ringCount -= availFrames * 2
            self.audioLock.unlock()

            if availFrames < needed {
                for i in availFrames..<needed {
                    leftBuf?[i] = 0
                    rightBuf?[i] = 0
                }
            }
            return noErr
        }

        engine.attach(node)
        engine.connect(node, to: engine.mainMixerNode, format: format)
        try? engine.start()
        self.audioEngine = engine
        self.sourceNode = node
    }

    private func stopAudio() {
        audioEngine?.stop()
        if let sourceNode {
            audioEngine?.detach(sourceNode)
        }
        audioEngine = nil
        sourceNode = nil
    }

    private func pushAudio(data: UnsafePointer<Int16>, frames: Int) {
        let samples = frames * 2
        let cap = audioRing.count
        audioLock.lock()
        for i in 0..<samples {
            if ringCount < cap {
                audioRing[ringWriteIdx] = data[i]
                ringWriteIdx = (ringWriteIdx + 1) % cap
                ringCount += 1
            } else {
                // Overwrite oldest sample if ring buffer is full to keep latency bounded.
                audioRing[ringWriteIdx] = data[i]
                ringWriteIdx = (ringWriteIdx + 1) % cap
                ringReadIdx = (ringReadIdx + 1) % cap
            }
        }
        audioLock.unlock()
    }

    // MARK: - Input

    private func queryJoypad(id: UInt32) -> Bool {
        guard let inputProvider else { return false }
        let button: NxButton? = switch Int32(id) {
        case NX_RETRO_JOYPAD_B: .b
        case NX_RETRO_JOYPAD_Y: .y
        case NX_RETRO_JOYPAD_SELECT: .select
        case NX_RETRO_JOYPAD_START: .start
        case NX_RETRO_JOYPAD_UP: .up
        case NX_RETRO_JOYPAD_DOWN: .down
        case NX_RETRO_JOYPAD_LEFT: .left
        case NX_RETRO_JOYPAD_RIGHT: .right
        case NX_RETRO_JOYPAD_A: .a
        case NX_RETRO_JOYPAD_X: .x
        case NX_RETRO_JOYPAD_L: .l1
        case NX_RETRO_JOYPAD_R: .r1
        case NX_RETRO_JOYPAD_L2: .l2
        case NX_RETRO_JOYPAD_R2: .r2
        case NX_RETRO_JOYPAD_L3: .l3
        case NX_RETRO_JOYPAD_R3: .r3
        default: nil
        }
        guard let button else { return false }
        return inputProvider(button)
    }
}
