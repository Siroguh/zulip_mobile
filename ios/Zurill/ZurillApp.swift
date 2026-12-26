import SwiftUI
import ZurillCore

@main struct ZurillApp: App {
    var body: some Scene {
        WindowGroup { RootView().tint(.primary) }
    }
}

private struct RootView: View {
    @State private var store = AccountStore()
    @State private var workspace: Workspace?
    @State private var restoring = true
    @State private var blocked = false
    @State private var problem: String?
    @State private var busy = false

    var body: some View {
        ZStack {
            if let workspace {
                Conversations(workspace: workspace) { Task { await signOut() } }
                    .onChange(of: workspace.revoked) { _, revoked in
                        if revoked { Task { await signOut(revoked: true) } }
                    }
            } else if restoring {
                ProgressView("Opening Zurill…")
            } else if blocked {
                ContentUnavailableView {
                    Label("Can’t open this account", systemImage: "lock")
                } description: { Text(problem ?? "") } actions: {
                    Button("Try again") { Task { await restore() } }.buttonStyle(.bordered)
                    Button("Remove account", role: .destructive) { Task { await signOut() } }
                }
            } else {
                SignIn(busy: busy, problem: problem, login: login, demo: demo)
            }
        }
        .disabled(busy)
        .task { if restoring { await restore() } }
    }

    private func restore() async {
        restoring = true
        defer { restoring = false }
        do {
            guard let account = try await store.load() else { blocked = false; return }
            workspace = try await Workspace.connect(account.credentials(), expectedUser: account.userID)
            blocked = false
        } catch {
            blocked = true
            problem = (error as? ClientError)?.localizedDescription ?? "Unlock this device and try again."
        }
    }

    private func login(_ account: Account, remember: Bool) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            let credentials = try account.credentials()
            let next = try await Workspace.connect(credentials)
            if remember {
                try await store.save(Account(address: credentials.origin.absoluteString, email: account.email,
                                             key: account.key, userID: next.me.userID))
            }
            problem = nil
            workspace = next
        } catch is AccountStore.Failure {
            problem = "Couldn’t save your account in Keychain. Try signing in without remembering it."
        } catch { problem = (error as? ClientError ?? .invalidData).localizedDescription }
    }

    private func demo() async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        do {
            func fixture(_ name: String) throws -> Data {
                guard let url = Bundle.main.url(forResource: name, withExtension: "json") else { throw ClientError.invalidData }
                return try Data(contentsOf: url)
            }
            workspace = try await Workspace.sample(profile: fixture("profile"), messages: fixture("messages"))
            problem = nil
        } catch { problem = "Couldn’t load the demo workspace." }
    }

    private func signOut(revoked: Bool = false) async {
        guard !busy else { return }
        busy = true
        defer { busy = false }
        let demo = workspace?.demo == true
        workspace?.close()
        workspace = nil
        do {
            if !demo { try await store.clear() }
            blocked = false
            problem = revoked ? "Sign in again to access this account." : nil
        } catch {
            blocked = true
            problem = "Couldn’t remove the saved account from Keychain. Unlock the device and retry removal."
        }
    }
}

private struct SignIn: View {
    let busy: Bool
    let problem: String?
    let login: @MainActor (Account, Bool) async -> Void
    let demo: @MainActor () async -> Void
    @Environment(\.scenePhase) private var phase
    @State private var address = ""
    @State private var email = ""
    @State private var key = ""
    @State private var remember = true

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Image("ZurillLogo").resizable().scaledToFit().frame(height: 44).accessibilityLabel("Zurill")
                Text("Sign in with a Zulip API key").font(.title3.weight(.semibold))
                Text("Find your key in Zulip under Settings → Account & privacy → API key. Only enter the address of an organization you trust.")
                    .font(.subheadline).foregroundStyle(.secondary)
                TextField("Organization URL", text: $address).keyboardType(.URL).textContentType(.URL)
                TextField("Email", text: $email).keyboardType(.emailAddress).textContentType(.username)
                SecureField("API key", text: $key).privacySensitive()
                Toggle("Remember on this device", isOn: $remember)
                if let problem { Text(problem).foregroundStyle(.red).accessibilityLabel("Sign-in error: \(problem)") }
                if busy { ProgressView().frame(maxWidth: .infinity) }
                Button {
                    let account = Account(address: address, email: email, key: key, userID: nil)
                    key = ""
                    Task { await login(account, remember) }
                } label: { Text("Sign in").frame(maxWidth: .infinity, minHeight: 36) }
                    .buttonStyle(.borderedProminent).tint(.primary).foregroundStyle(Color(uiColor: .systemBackground))
                    .disabled(address.isEmpty || email.isEmpty || key.isEmpty)
                Button { Task { await demo() } } label: { Text("Try demo workspace").frame(maxWidth: .infinity, minHeight: 44) }
            }
            .textInputAutocapitalization(.never).autocorrectionDisabled().textFieldStyle(.roundedBorder)
            .frame(maxWidth: 450).padding(24).padding(.top, 40).frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .onChange(of: phase) { _, next in if next == .background { key = "" } }
    }
}
