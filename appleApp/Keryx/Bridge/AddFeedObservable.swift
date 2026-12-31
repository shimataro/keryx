import KeryxShared
import Observation

/// Mirrors `AddFeedController.state` as an `@Observable` property, the same pattern
/// `HomeObservable` uses for `HomeViewModel`. One instance per sheet presentation.
@MainActor
@Observable
final class AddFeedObservable {
    let controller: AddFeedController
    /// Starts from the controller's current state, not an empty one: the URL field is focused as the
    /// sheet appears, and a field showing an empty placeholder state would write it back over a URL
    /// the sheet was opened with (`initialUrl`) before the first collected value arrived.
    private(set) var state: AddFeedState

    init(controller: AddFeedController) {
        self.controller = controller
        self.state = controller.state.value
    }

    func startObserving() async {
        for await v in controller.state {
            state = v
        }
    }
}
