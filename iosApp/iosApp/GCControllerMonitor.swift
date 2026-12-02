import Foundation
import GameController
import shared

/// Monitors iOS `GCController` connections (Backbone, DualSense, Xbox, MFi) and routes inputs
/// either to the Compose menu (`IosPadInputBus`) or to the active `LibretroHost` game session.
final class GCControllerMonitor: ObservableObject {
    static let shared = GCControllerMonitor()

    @Published private(set) var isConnected: Bool = false
    private var started = false

    private init() {}

    func start() {
        guard !started else { return }
        started = true

        NotificationCenter.default.addObserver(
            self,
            selector: #selector(controllerDidConnect(_:)),
            name: .GCControllerDidConnect,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(controllerDidDisconnect(_:)),
            name: .GCControllerDidDisconnect,
            object: nil
        )

        for controller in GCController.controllers() {
            configure(controller)
        }
        updateConnectionState()
        GCController.startWirelessControllerDiscovery(completionHandler: nil)
    }

    @objc private func controllerDidConnect(_ notification: Notification) {
        if let controller = notification.object as? GCController {
            configure(controller)
        }
        updateConnectionState()
    }

    @objc private func controllerDidDisconnect(_ notification: Notification) {
        updateConnectionState()
    }

    private func updateConnectionState() {
        let connected = GCController.controllers().contains {
            $0.extendedGamepad != nil || $0.microGamepad != nil
        }
        DispatchQueue.main.async {
            self.isConnected = connected
        }
    }

    private func configure(_ controller: GCController) {
        guard let pad = controller.extendedGamepad else { return }

        bind(pad.buttonA, button: .a)
        bind(pad.buttonB, button: .b)
        bind(pad.buttonX, button: .x)
        bind(pad.buttonY, button: .y)
        bind(pad.leftShoulder, button: .l1)
        bind(pad.rightShoulder, button: .r1)
        bind(pad.buttonMenu, button: .start)
        if let options = pad.buttonOptions {
            bind(options, button: .select)
        }

        pad.dpad.up.pressedChangedHandler = { _, _, pressed in
            self.dispatch(button: .up, pressed: pressed)
        }
        pad.dpad.down.pressedChangedHandler = { _, _, pressed in
            self.dispatch(button: .down, pressed: pressed)
        }
        pad.dpad.left.pressedChangedHandler = { _, _, pressed in
            self.dispatch(button: .left, pressed: pressed)
        }
        pad.dpad.right.pressedChangedHandler = { _, _, pressed in
            self.dispatch(button: .right, pressed: pressed)
        }
    }

    private func bind(_ input: GCControllerButtonInput, button: NxButton) {
        input.pressedChangedHandler = { _, _, pressed in
            self.dispatch(button: button, pressed: pressed)
        }
    }

    private func dispatch(button: NxButton, pressed: Bool) {
        if LibretroHost.shared.activeSession != nil {
            LibretroHost.shared.setControllerButton(button, pressed: pressed)
        } else {
            DispatchQueue.main.async {
                IosPadInputBus.shared.emit(button: button, down: pressed)
            }
        }
    }
}
