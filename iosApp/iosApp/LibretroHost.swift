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
    private var coreHandle: UnsafeMutableRawPointer?
    private var pressedButtons = Set<NxButton>()
    private let inputLock = NSLock()

    private override init() {
        super.init()
    }

    func launchGame(request: IosGameLaunchRequest, onSessionEnded: @escaping () -> Void) {
        DispatchQueue.main.async {
            self.loadCoreFrameworkIfPresent(path: request.coreFrameworkPath)
            self.activeSession = ActiveIosGameSession(request: request, onEnded: onSessionEnded)
        }
    }

    func endCurrentSession() {
        unloadCoreFramework()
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

    private func loadCoreFrameworkIfPresent(path: String?) {
        unloadCoreFramework()
        guard let path = path, !path.isEmpty else { return }
        coreHandle = dlopen(path, RTLD_NOW | RTLD_LOCAL)
    }

    private func unloadCoreFramework() {
        if let handle = coreHandle {
            dlclose(handle)
            coreHandle = nil
        }
    }
}

/// Full-screen SwiftUI emulation host with virtual controller, `GCController` support,
/// and 1.5-second press-and-hold Touchscreen Lock toggle.
struct IosGameScreenView: View {
    let session: ActiveIosGameSession
    let onExit: () -> Void

    @ObservedObject private var padMonitor = GCControllerMonitor.shared
    @State private var touchLocked = false
    @State private var lockHoldProgress: CGFloat = 0
    @State private var lockHoldTimer: Timer?

    private let unlockHoldSeconds: TimeInterval = 1.5

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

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

                if !padMonitor.isConnected {
                    VirtualControllerOverlay(disabled: touchLocked) { button, pressed in
                        LibretroHost.shared.setControllerButton(button, pressed: pressed)
                    }
                    .padding(.bottom, 20)
                }
            }
            .allowsHitTesting(!touchLocked)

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
    }

    private var coreStatusLabel: String {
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
