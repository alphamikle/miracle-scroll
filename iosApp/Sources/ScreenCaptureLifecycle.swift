import Combine
import Foundation

@MainActor
final class ScreenCaptureLifecycle: ObservableObject {
    enum Phase: Equatable {
        case idle
        case choosing(UUID)
        case starting(UUID)
        case recording(UUID)
        case finishing(UUID)
        case ready

        var id: UUID? {
            switch self {
            case .idle, .ready: return nil
            case .choosing(let id), .starting(let id), .recording(let id), .finishing(let id): return id
            }
        }
    }

    @Published private(set) var phase = Phase.idle
    @Published private(set) var errorMessage: String?
    private let root: () -> URL?
    private var draft: Inbox.CaptureDraft?

    init(root: @escaping () -> URL? = { Inbox.root }) {
        self.root = root
    }

    func begin() -> UUID? {
        guard phase == .idle else { return nil }
        errorMessage = nil
        let id = UUID()
        phase = .choosing(id)
        return id
    }

    func selectDisplay(for id: UUID) throws -> URL? {
        guard phase == .choosing(id) else { return nil }
        let draft = try Inbox.CaptureDraft(in: root(), format: .mpeg4)
        self.draft = draft
        phase = .starting(id)
        return draft.movie
    }

    func didStartRecording(_ id: UUID) {
        guard phase == .starting(id) else { return }
        phase = .recording(id)
    }

    func beginFinishing(_ id: UUID) -> Bool {
        guard phase == .recording(id) || phase == .starting(id) else { return false }
        phase = .finishing(id)
        return true
    }

    func complete(_ id: UUID) {
        guard phase.id == id, let draft else { return }
        do {
            try draft.publish()
            reset(to: .ready)
        } catch {
            errorMessage = "Miracle Scroll couldn’t save a playable recording."
            reset()
        }
    }

    func cancelPicker(_ id: UUID) {
        guard phase == .choosing(id) else { return }
        reset()
    }

    func fail(_ id: UUID, message: String) {
        guard phase.id == id else { return }
        errorMessage = message
        reset()
    }

    private func reset(to next: Phase = .idle) {
        draft?.discard()
        draft = nil
        phase = next
    }
}
