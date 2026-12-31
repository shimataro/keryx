import Foundation
import KeryxShared
import Testing

/// A step the tests never reach: only the observable's initial state is under test.
private final class UnusedStep: NSObject, KotlinSuspendFunction1 {
    func __invoke(p1: Any?, completionHandler: @escaping @Sendable (Any?, (any Error)?) -> Void) {
        Issue.record("AddFeedController ran a step the test did not expect")
        completionHandler(nil, nil)
    }
}

@MainActor
struct AddFeedObservableTests {
    /// The Add feed sheet focuses its URL field as it appears, so the field must show the URL the
    /// sheet was opened with (a shared or `feed:` link) from the start: an empty first state would
    /// be written back over it before the controller's flow was collected.
    @Test func startsFromTheControllersUrl() {
        let controller = AddFeedController(
            resolvePreview: UnusedStep(), subscribeFeeds: UnusedStep(), initialUrl: "example.com/feed"
        )
        let observable = AddFeedObservable(controller: controller)
        #expect(observable.state.url == "example.com/feed")
    }
}
