import UIKit

final class ShareController: UIViewController {
    private var transfer: Task<Void, Never>?
    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        let icon = UIImageView(image: UIImage(systemName: "photo.stack", withConfiguration: UIImage.SymbolConfiguration(pointSize: 46)))
        icon.tintColor = .systemTeal
        icon.contentMode = .scaleAspectFit
        let label = UILabel()
        label.text = "Sending to Miracle Scroll…"
        label.textAlignment = .center
        label.numberOfLines = 0
        label.font = .preferredFont(forTextStyle: .headline)
        label.adjustsFontForContentSizeCategory = true
        let button = UIButton(type: .system)
        button.configuration = .tinted()
        button.configuration?.title = "Cancel"
        button.addTarget(self, action: #selector(close), for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [icon, label, button])
        stack.axis = .vertical
        stack.spacing = 22
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            stack.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 32),
            stack.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -32),
            button.heightAnchor.constraint(greaterThanOrEqualToConstant: 48)
        ])
        let providers = (extensionContext?.inputItems as? [NSExtensionItem] ?? []).flatMap { $0.attachments ?? [] }
        transfer = Task { [weak self] in
            do {
                try await Inbox.save(providers)
                icon.image = UIImage(systemName: "checkmark.circle", withConfiguration: UIImage.SymbolConfiguration(pointSize: 46))
                label.text = "Open Miracle Scroll to review your import."
            } catch {
                label.text = "Couldn’t copy these files. Share screenshots together or one recording."
            }
            button.configuration?.title = "Done"
            self?.transfer = nil
        }
    }

    @objc private func close() {
        if let transfer {
            transfer.cancel()
            extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
        } else {
            extensionContext?.completeRequest(returningItems: nil)
        }
    }
}
