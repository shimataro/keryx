import KeryxShared
import SwiftUI

/// The add-feed sheet: type a URL → preview (a single feed, or candidates discovered on an HTML
/// page) → pick candidates → subscribe. State machine lives entirely in `AddFeedController`; this
/// view only renders it and forwards actions. See `AddFeedController.kt`'s own doc.
///
/// Takes no Home, so the share extension can show it too, with a controller that has no database
/// behind it (`ShareExtensionSdk`).
struct AddFeedSheet: View {
    /// Whether a URL is one the user already subscribes to. Called from `body`, so an observable it
    /// reads (`HomeObservable.subscribedFeedUrls`) keeps the hint up to date.
    let isSubscribed: (String) -> Bool
    @Binding var isPresented: Bool
    /// Closes the sheet once a submit has subscribed — only if this sheet is still the one presented
    /// (`SidebarDialogState.closeAddFeed(openedAs:)`), since the submit can finish after it was replaced.
    let onSubscribed: () -> Void
    /// Previews the starting URL as the sheet appears, rather than once the user confirms.
    let previewOnAppear: Bool
    /// A button shown only while the preview has failed.
    let fallback: Fallback?

    /// A way out for a link the sheet could not preview (the share extension's "check it in Keryx").
    struct Fallback {
        let label: String
        /// Called with the URL in the field.
        let action: (String) -> Void
    }

    @State private var addFeed: AddFeedObservable
    @State private var previewedOnAppear = false
    @FocusState private var urlFieldFocused: Bool

    /// - Parameters:
    ///   - makeController: Makes the sheet's controller for a starting URL (`newAddFeedController`).
    ///   - initialUrl: What the URL field starts with — a link handed in from outside the app, or
    ///     empty. Not previewed until the user confirms, as if it had been typed, unless
    ///     `previewOnAppear`.
    init(
        makeController: (String) -> AddFeedController,
        isSubscribed: @escaping (String) -> Bool,
        initialUrl: String = "",
        isPresented: Binding<Bool>,
        onSubscribed: @escaping () -> Void,
        previewOnAppear: Bool = false,
        fallback: Fallback? = nil
    ) {
        self.isSubscribed = isSubscribed
        self._isPresented = isPresented
        self.onSubscribed = onSubscribed
        self.previewOnAppear = previewOnAppear
        self.fallback = fallback
        self._addFeed = State(initialValue: AddFeedObservable(controller: makeController(initialUrl)))
    }

    private var alreadySubscribed: Bool {
        isSubscribed(addFeed.state.url)
    }

    var body: some View {
        #if os(iOS)
        // iOS's own form sheet: the title and Cancel / confirm in the navigation bar, the fields in
        // a grouped form — the same shape as `NamePromptSheet`'s.
        NavigationStack {
            Form {
                Section {
                    urlField
                        .keyboardType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    statusContent
                }
                if let candidates = discoveredCandidates {
                    candidatesSection(candidates)
                } else if hasSinglePreview {
                    Section { previewContent }
                }
                if hasMessages {
                    Section { messagesContent }
                }
            }
            .navigationTitle(L("home_add_feed"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(L("common_cancel"), role: .cancel) { isPresented = false }
                }
                ToolbarItem(placement: .confirmationAction) {
                    confirmButton
                }
            }
        }
        .presentationDetents([.medium, .large])
        .task { await addFeed.startObserving() }
        .task { previewIfAskedOnAppear() }
        #else
        VStack(alignment: .leading, spacing: 16) {
            Text(L("home_add_feed"))
                .font(.headline)

            urlField
                .textFieldStyle(.roundedBorder)

            statusContent

            previewContent

            messagesContent

            HStack {
                Spacer()
                Button(L("common_cancel"), role: .cancel) { isPresented = false }
                    .keyboardShortcut(.cancelAction)
                confirmButton
                    .keyboardShortcut(.defaultAction)
            }
        }
        .padding()
        .frame(minWidth: 420)
        .task { await addFeed.startObserving() }
        .task { previewIfAskedOnAppear() }
        #endif
    }

    // The URL field stays editable through preview, matching Compose's own dialog — only
    // subscribing (not previewing) disables it, unlike the earlier `phase != nil` check.
    private var urlField: some View {
        TextField(L("home_add_feed_hint"), text: urlBinding)
            .focused($urlFieldFocused)
            .disabled(addFeed.state.phase == .subscribing)
            .onSubmit { submit() }
            .task { urlFieldFocused = true }
    }

    private var confirmButton: some View {
        Button(L(addFeed.state.hasResult ? "home_add_feed_subscribe" : "home_add_feed_confirm")) { submit() }
            .disabled(!addFeed.state.confirmEnabled)
    }

    /// The "already subscribed" hint and the in-flight preview/subscribe progress.
    @ViewBuilder
    private var statusContent: some View {
        if alreadySubscribed {
            Text(L("home_already_subscribed"))
                .font(.caption)
                .foregroundStyle(.secondary)
        }

        if let phase = addFeed.state.phase {
            HStack(spacing: 6) {
                ProgressView().controlSize(.small)
                Text(L(phase == .previewing ? "home_add_feed_loading_preview" : "home_add_feed_loading_subscribe"))
                    .font(.caption)
            }
        }
    }

    /// The error and partial-subscribe result lines.
    @ViewBuilder
    private var messagesContent: some View {
        if let error = addFeed.state.error {
            Text(errorKindMessage(error.errorKind))
                .font(.caption)
                .foregroundStyle(.red)
        }

        if let partial = addFeed.state.partialResult {
            Text(LF("apple_add_feed_partial_result", Int64(partial.first?.intValue ?? 0), Int64(partial.second?.intValue ?? 0)))
                .font(.caption)
                .foregroundStyle(.red)
        }

        if let fallback, previewFailed {
            Button(fallback.label) { fallback.action(addFeed.state.url) }
        }
    }

    /// The last preview failed and nothing has replaced it (the error goes once the URL is edited).
    private var previewFailed: Bool {
        addFeed.state.error != nil && addFeed.state.preview == nil && addFeed.state.phase == nil
    }

    private func previewIfAskedOnAppear() {
        guard previewOnAppear, !previewedOnAppear else { return }
        previewedOnAppear = true
        submit()
    }

    private var hasMessages: Bool {
        addFeed.state.error != nil || addFeed.state.partialResult != nil
    }

    private var hasSinglePreview: Bool {
        guard let preview = addFeed.state.preview else { return false }
        if case .single = onEnum(of: preview) { return true }
        return false
    }

    private var discoveredCandidates: [DiscoveredFeedLink]? {
        guard let preview = addFeed.state.preview, case .multiple(let multiple) = onEnum(of: preview) else { return nil }
        return multiple.candidates
    }

    private var urlBinding: Binding<String> {
        Binding(
            get: { addFeed.state.url },
            set: { addFeed.controller.setUrl(url: $0) }
        )
    }

    /// The single-feed preview (title + article count) or the discovered-candidates list —
    /// matches Compose's own `when (preview)` (`AddFeedDialog.kt`).
    @ViewBuilder
    private var previewContent: some View {
        if let preview = addFeed.state.preview {
            switch onEnum(of: preview) {
            case .single(let single):
                VStack(alignment: .leading, spacing: 2) {
                    Text(single.title).font(.subheadline.bold())
                    Text(LF("home_add_feed_article_count", Int64(single.articleCount)))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            case .multiple(let multiple):
                candidatesList(multiple.candidates)
            case .failed:
                EmptyView()
            }
        }
    }

    private func candidatesList(_ candidates: [DiscoveredFeedLink]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            candidatesHeader(candidates)

            List(candidates, id: \.url) { candidate in
                candidateToggle(candidate)
            }
            .frame(minHeight: 120, maxHeight: 240)
        }
    }

    #if os(iOS)
    /// The candidates as rows of the sheet's own form — a `List` nested inside a `Form` would
    /// scroll on its own, inside the form's scrolling.
    private func candidatesSection(_ candidates: [DiscoveredFeedLink]) -> some View {
        Section {
            ForEach(candidates, id: \.url) { candidate in
                candidateToggle(candidate)
            }
        } header: {
            candidatesHeader(candidates)
                .textCase(nil)
        }
    }
    #endif

    private func candidatesHeader(_ candidates: [DiscoveredFeedLink]) -> some View {
        let selectedCount = candidates.filter { addFeed.state.selectedCandidates.contains($0.url) }.count
        let allSelected = !candidates.isEmpty && selectedCount == candidates.count

        return VStack(alignment: .leading, spacing: 8) {
            Text(L("home_add_feed_links_found")).font(.subheadline.bold())
            Text(L("home_add_feed_select_links"))
                .font(.caption)
                .foregroundStyle(.secondary)

            HStack {
                Button(L(allSelected ? "home_add_feed_clear_all" : "home_add_feed_select_all")) {
                    if allSelected {
                        addFeed.controller.clearCandidates()
                    } else {
                        addFeed.controller.selectAllCandidates()
                    }
                }
                Spacer()
                Text(LF("home_add_feed_selected_count", Int64(selectedCount), Int64(candidates.count)))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private func candidateToggle(_ candidate: DiscoveredFeedLink) -> some View {
        Toggle(isOn: candidateBinding(candidate.url)) {
            VStack(alignment: .leading) {
                Text(candidate.title ?? candidate.url)
                HStack(spacing: 4) {
                    if let typeLabel = feedTypeLabel(candidate.type) {
                        Text(typeLabel)
                    }
                }
                .font(.caption)
                .foregroundStyle(.secondary)
            }
        }
    }

    private func feedTypeLabel(_ type: DiscoveredFeedType?) -> String? {
        switch type {
        case .rss: return L("home_add_feed_type_rss")
        case .atom: return L("home_add_feed_type_atom")
        case nil: return nil
        }
    }

    private func candidateBinding(_ url: String) -> Binding<Bool> {
        Binding(
            get: { addFeed.state.selectedCandidates.contains(url) },
            set: { addFeed.controller.toggleCandidate(candidateUrl: url, checked: $0) }
        )
    }

    @MainActor
    private func submit() {
        let controller = addFeed.controller
        let onSubscribed = onSubscribed
        Task { @MainActor in
            let closeOnSuccess = try? await controller.submit()
            if closeOnSuccess == true {
                onSubscribed()
            }
        }
    }
}
