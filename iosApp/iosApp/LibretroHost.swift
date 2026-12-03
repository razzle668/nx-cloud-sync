import Foundation
import SwiftUI
import Darwin
import shared

final class ActiveIosGameSession: Identifiable {
    let id = UUID()
    let request: IosGameLaunchRequest
    let onEnded: () -> Void

    init(request: IosGameLaunchRequest, onEnded: @escaping () -> Void) {
        self.request = request
        self.onEnded = onEnded
    }
}

/// Native iOS Libretro host bridge.
///
/// Loads bundled static/embedded `.framework` Libretro cores from `iosApp/Frameworks/`
/// (`Bundle.main.privateFrameworksPath`), drives `GCController` + virtual pad input, and
/// coordinates the 1.5-second press-and-hold Touchscreen Lock toggle.
final class LibretroHost: NSObject, ObservableObject, IosLibretroBridge {
    static let shared = LibretroHost()

    @Published var activeSession: ActiveIosGameSession?
    let runner = LibretroCoreRunner()
    private var pressedButtons = Set<NxButton>()
    private let inputLock = NSLock()

    private override init() {
        super.init()
    }

    func launchGame(request: IosGameLaunchRequest, onSessionEnded: @escaping () -> Void) {
        DispatchQueue.main.async {
            self.activeSession = ActiveIosGameSession(request: request, onEnded: onSessionEnded)
            self.runner.start(request: request) { [weak self] button in
                self?.isButtonPressed(button) ?? false
            }
        }
    }

    func endCurrentSession() {
        runner.stop()
        let ended = activeSession?.onEnded
        activeSession = nil
        ended?()
    }

    func setControllerButton(_ button: NxButton, pressed: Bool) {
        inputLock.lock()
        if pressed {
            pressedButtons.insert(button)
        } else {
            pressedButtons.remove(button)
        }
        inputLock.unlock()
    }

    func isButtonPressed(_ button: NxButton) -> Bool {
        inputLock.lock()
        let result = pressedButtons.contains(button)
        inputLock.unlock()
        return result
    }

    }
}

/// Full-screen SwiftUI emulation host with virtual controller, `GCController` support,
/// and 1.5-second press-and-hold Touchscreen Lock toggle.
struct IosGameScreenView: View {
    let session: ActiveIosGameSession
    let onExit: () -> Void

    @ObservedObject private var padMonitor = GCControllerMonitor.shared
    @ObservedObject private var runner = LibretroHost.shared.runner
    @AppStorage("nx.ds_hide_overlay") private var dsHideOverlay = false
    @AppStorage("nx.ds_full_screen") private var dsFullScreen = false
    @State private var hudVisible = true
    @State private var touchLocked = false
    @State private var lockHoldProgress: CGFloat = 0
    @State private var lockHoldTimer: Timer?
    @State private var lastDsTouch: CGPoint?

    private let unlockHoldSeconds: TimeInterval = 1.5

    private var isDs: Bool {
        session.request.systemTag.uppercased() == "NDS"
    }

    private var isImmersive: Bool {
        isDs && (dsFullScreen || dsHideOverlay)
    }

    private var showVirtualPad: Bool {
        !padMonitor.isConnected && !(isDs && dsHideOverlay)
    }

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            if isDs {
                GeometryReader { geo in
                    let landscape = geo.size.width > geo.size.height
                    let full = dsFullScreen || dsHideOverlay
                    let reserveBottom: CGFloat = (showVirtualPad && !landscape && !full) ? 160 : 0
                    let reserveTop: CGFloat = (hudVisible && !full) ? 56 : 0
                    let availW = max(1, geo.size.width)
                    let availH = max(1, geo.size.height - reserveTop - reserveBottom)

                    dsDualScreenView(availW: availW, availH: availH, landscape: landscape)
                        .frame(width: availW, height: availH)
                        .position(x: geo.size.width / 2, y: reserveTop + availH / 2)
                }
                .ignoresSafeArea(isImmersive ? .all : .container, edges: isImmersive ? .all : [])
            } else {
                RetroVideoSurface(runner: runner)
                    .ignoresSafeArea()
            }

            if hudVisible || !isImmersive {
                VStack(spacing: 12) {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(session.request.displayName)
                                .font(.headline)
                                .foregroundColor(.white)
                            Text(coreStatusLabel)
                                .font(.caption)
                                .foregroundColor(.gray)
                        }
                        Spacer()

                        if !touchLocked {
                            if isDs {
                                Button(action: { dsHideOverlay.toggle() }) {
                                    Image(systemName: dsHideOverlay ? "gamecontroller" : "eye.slash")
                                        .font(.caption.bold())
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(dsHideOverlay ? Color.white.opacity(0.32) : Color.white.opacity(0.15))
                                        .foregroundColor(.white)
                                        .cornerRadius(8)
                                }

                                Button(action: {
                                    dsFullScreen.toggle()
                                    if dsFullScreen { hudVisible = false }
                                }) {
                                    Image(systemName: dsFullScreen ? "arrow.down.right.and.arrow.up.left" : "arrow.up.left.and.arrow.down.right")
                                        .font(.caption.bold())
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(dsFullScreen ? Color.white.opacity(0.32) : Color.white.opacity(0.15))
                                        .foregroundColor(.white)
                                        .cornerRadius(8)
                                }
                            }

                            Button(action: { touchLocked = true }) {
                                Label("Lock Touch", systemImage: "lock.fill")
                                    .font(.caption.bold())
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 6)
                                    .background(Color.white.opacity(0.15))
                                    .foregroundColor(.white)
                                    .cornerRadius(8)
                            }

                            Button(action: onExit) {
                                Label("Quit", systemImage: "xmark.circle.fill")
                                    .font(.caption.bold())
                                    .padding(.horizontal, 10)
                                    .padding(.vertical, 6)
                                    .background(Color.red.opacity(0.75))
                                    .foregroundColor(.white)
                                    .cornerRadius(8)
                            }
                        }
                    }
                    .padding(.horizontal, 16)
                    .padding(.top, 12)

                    Spacer()

                    if showVirtualPad {
                        VirtualControllerOverlay(disabled: touchLocked) { button, pressed in
                            LibretroHost.shared.setControllerButton(button, pressed: pressed)
                        }
                        .padding(.bottom, 20)
                    }
                }
                .allowsHitTesting(!touchLocked)
            }

            if isImmersive && !hudVisible && !touchLocked {
                VStack {
                    HStack(spacing: 8) {
                        Button(action: { hudVisible = true }) {
                            Image(systemName: "slider.horizontal.3")
                                .font(.caption.bold())
                                .padding(8)
                                .background(Color.black.opacity(0.45))
                                .foregroundColor(.white.opacity(0.6))
                                .clipShape(Circle())
                        }
                        if dsHideOverlay {
                            Button(action: { dsHideOverlay = false }) {
                                Image(systemName: "gamecontroller.fill")
                                    .font(.caption.bold())
                                    .padding(8)
                                    .background(Color.black.opacity(0.45))
                                    .foregroundColor(.white.opacity(0.6))
                                    .clipShape(Circle())
                            }
                        }
                        Spacer()
                    }
                    .padding(.top, 12)
                    .padding(.leading, 12)
                    Spacer()
                }
            }

            if touchLocked {
                Color.black.opacity(0.01)
                    .ignoresSafeArea()
                    .contentShape(Rectangle())

                VStack {
                    HStack {
                        Spacer()
                        HStack(spacing: 8) {
                            ZStack {
                                Circle()
                                    .stroke(Color.white.opacity(0.25), lineWidth: 3)
                                    .frame(width: 22, height: 22)
                                Circle()
                                    .trim(from: 0, to: lockHoldProgress)
                                    .stroke(Color.white, style: StrokeStyle(lineWidth: 3, lineCap: .round))
                                    .rotationEffect(.degrees(-90))
                                    .frame(width: 22, height: 22)
                                Image(systemName: "lock.fill")
                                    .font(.system(size: 10))
                                    .foregroundColor(.white)
                            }
                            Text("Hold 1.5s to unlock")
                                .font(.caption.bold())
                                .foregroundColor(.white)
                        }
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Color.black.opacity(0.75))
                        .cornerRadius(20)
                        .gesture(
                            DragGesture(minimumDistance: 0)
                                .onChanged { _ in startUnlockHold() }
                                .onEnded { _ in cancelUnlockHold() }
                        )
                    }
                    .padding(.top, 16)
                    .padding(.trailing, 16)
                    Spacer()
                }
            }
        }
        .statusBar(hidden: isImmersive)
        .modifier(PersistentSystemOverlaysModifier(hidden: isImmersive))
    }

    @ViewBuilder
    private func dsDualScreenView(availW: CGFloat, availH: CGFloat, landscape: Bool) -> some View {
        let aspect: CGFloat = 4.0 / 3.0
        if landscape {
            let screenW = min(availW / 2.0, availH * aspect)
            let screenH = screenW / aspect
            HStack(spacing: 0) {
                dsScreenBox(label: "TOP", width: screenW, height: screenH, touchable: false)
                dsScreenBox(label: "TOUCH", width: screenW, height: screenH, touchable: true)
            }
        } else {
            let screenW = min(availW, (availH / 2.0) * aspect)
            let screenH = screenW / aspect
            VStack(spacing: 0) {
                dsScreenBox(label: "TOP", width: screenW, height: screenH, touchable: false)
                dsScreenBox(label: "TOUCH", width: screenW, height: screenH, touchable: true)
            }
        }
    }

    private func dsScreenBox(label: String, width: CGFloat, height: CGFloat, touchable: Bool) -> some View {
        Rectangle()
            .fill(Color.white.opacity(0.04))
            .overlay(
                RoundedRectangle(cornerRadius: 2)
                    .stroke(Color.white.opacity(0.12), lineWidth: 1)
            )
            .frame(width: width, height: height)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        guard touchable, !touchLocked, width > 0, height > 0 else { return }
                        let nx = max(0.0, min(1.0, value.location.x / width))
                        let ny = max(0.0, min(1.0, value.location.y / height))
                        lastDsTouch = CGPoint(x: nx * 256.0, y: ny * 192.0)
                    }
                    .onEnded { _ in
                        if touchable { lastDsTouch = nil }
                    }
            )
    }

    private var coreStatusLabel: String {
        if let msg = runner.statusMessage {
            return msg
        }
        if let path = session.request.coreFrameworkPath {
            return "Core loaded: \(URL(fileURLWithPath: path).lastPathComponent)"
        }
        return "Bundled core missing: \(session.request.coreFrameworkName) (place in iosApp/Frameworks/)"
    }

    private func startUnlockHold() {
        guard lockHoldTimer == nil else { return }
        let start = Date()
        lockHoldTimer = Timer.scheduledTimer(withTimeInterval: 0.03, repeats: true) { timer in
            let elapsed = Date().timeIntervalSince(start)
            let progress = min(1.0, elapsed / unlockHoldSeconds)
            lockHoldProgress = CGFloat(progress)
            if progress >= 1.0 {
                timer.invalidate()
                lockHoldTimer = nil
                lockHoldProgress = 0
                touchLocked = false
            }
        }
    }

    private func cancelUnlockHold() {
        lockHoldTimer?.invalidate()
        lockHoldTimer = nil
        lockHoldProgress = 0
    }
}

private struct PersistentSystemOverlaysModifier: ViewModifier {
    let hidden: Bool
    func body(content: Content) -> some View {
        if #available(iOS 16.0, *) {
            content.persistentSystemOverlays(hidden ? .hidden : .automatic)
        } else {
            content
        }
    }
}

private struct VirtualControllerOverlay: View {
    let disabled: Bool
    let onButton: (NxButton, Bool) -> Void

    var body: some View {
        HStack {
            VStack(spacing: 6) {
                padButton("▲", .up)
                HStack(spacing: 24) {
                    padButton("◀", .left)
                    padButton("▶", .right)
                }
                padButton("▼", .down)
            }
            Spacer()
            HStack(spacing: 12) {
                padButton("SEL", .select)
                padButton("STR", .start)
            }
            Spacer()
            VStack(spacing: 6) {
                padButton("X", .x)
                HStack(spacing: 24) {
                    padButton("Y", .y)
                    padButton("A", .a)
                }
                padButton("B", .b)
            }
        }
        .padding(.horizontal, 24)
        .opacity(disabled ? 0.35 : 0.85)
    }

    private func padButton(_ label: String, _ button: NxButton) -> some View {
        Text(label)
            .font(.caption.bold())
            .foregroundColor(.white)
            .frame(width: 44, height: 44)
            .background(Color.white.opacity(0.18))
            .clipShape(Circle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in onButton(button, true) }
                    .onEnded { _ in onButton(button, false) }
            )
    }
}
