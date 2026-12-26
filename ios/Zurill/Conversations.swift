import SwiftUI
import ZurillCore

private enum Filter: String, CaseIterable {
    case recent = "Recent", unread = "Unread", direct = "Direct"
}

struct Conversations: View {
    let workspace: Workspace
    let signOut: () -> Void
    @State private var filter = Filter.recent
    @State private var search = ""
    @State private var confirm = false
    @Environment(\.scenePhase) private var phase

    private var results: [Summary] {
        workspace.summaries.filter { summary in
            if filter == .unread && summary.unread == 0 { return false }
            if filter == .direct && !summary.id.isDirect { return false }
            let row = summary.latest
            return search.isEmpty || [row.chat.channel ?? "", row.chat.title, row.sender, row.text].contains {
                $0.localizedCaseInsensitiveContains(search)
            }
        }
    }

    var body: some View {
        @Bindable var workspace = workspace
        let feed = workspace.window()
        NavigationSplitView {
            List(selection: $workspace.selected) {
                Picker("Conversations", selection: $filter) {
                    ForEach(Filter.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                }.pickerStyle(.segmented).listRowSeparator(.hidden)
                if let error = feed.error {
                    Retry(error: error) { await workspace.load(refresh: true) }
                }
                ForEach(results) { summary in
                    NavigationLink(value: summary.id) {
                        SummaryRow(summary: summary)
                    }
                    .task(id: workspace.revision) { await workspace.prepare(summary.id) }
                }
                if feed.loading {
                    ProgressView().frame(maxWidth: .infinity)
                } else if feed.error == nil {
                    if results.isEmpty { Text("No matching conversations in loaded messages.").foregroundStyle(.secondary) }
                    if !feed.oldest {
                        Button("Load older conversations") { Task { await workspace.load(older: true) } }
                            .frame(minHeight: 44)
                    }
                }
            }
            .listStyle(.plain).navigationTitle(workspace.organization).navigationBarTitleDisplayMode(.inline)
            .searchable(text: $search, prompt: "Search loaded conversations")
            .refreshable { await workspace.load(refresh: true) }
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Menu {
                        Text(workspace.me.fullName)
                        Button(workspace.demo ? "Leave demo" : "Sign out", role: .destructive) { confirm = true }
                    } label: { Label("Account", systemImage: "person.crop.circle") }
                    .confirmationDialog("Unsent replies on this device will be lost.", isPresented: $confirm, titleVisibility: .visible) {
                        Button(workspace.demo ? "Leave demo" : "Sign out", role: .destructive, action: signOut)
                    }
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { Task { await workspace.load(refresh: true) } } label: { Label("Refresh", systemImage: "arrow.clockwise") }
                        .disabled(feed.loading)
                }
            }
        } detail: {
            if let selected = workspace.selected, let chat = workspace.summaries.first(where: { $0.id == selected })?.latest.chat {
                ThreadView(workspace: workspace, chat: chat).id(selected)
            } else {
                ContentUnavailableView("Select a conversation", systemImage: "bubble.left.and.bubble.right")
            }
        }
        .task { await workspace.load() }
        .onChange(of: phase) { previous, next in
            if previous != .active && next == .active && !workspace.demo && !workspace.summaries.isEmpty {
                Task { await workspace.load(refresh: true) }
            }
        }
    }
}

private struct SummaryRow: View {
    let summary: Summary
    var body: some View {
        let row = summary.latest
        VStack(alignment: .leading, spacing: 5) {
            HStack {
                if let channel = row.chat.channel { Text("#\(channel)").lineLimit(1) }
                else { Label("Direct", systemImage: "person.2") }
                Spacer()
                Text(row.sent, style: .relative).lineLimit(1)
            }.font(.caption).foregroundStyle(.secondary)
            HStack {
                Text(row.chat.title).font(.headline).lineLimit(2)
                Spacer()
                if summary.unread > 0 {
                    Text(summary.unread.formatted()).font(.caption.bold()).monospacedDigit()
                        .padding(.horizontal, 7).padding(.vertical, 3).background(.quaternary, in: Capsule())
                        .accessibilityLabel("\(summary.unread) unread in loaded messages")
                }
            }
            (Text(verbatim: row.sender + ": ") + formatted(row, compact: true)).lineLimit(2)
                .font(.subheadline).foregroundStyle(.secondary)
        }.padding(.vertical, 6)
    }
}

private func formatted(_ message: ZurillCore.Message, compact: Bool = false) -> Text {
    var text = AttributedString()
    var budget = compact ? 240 : Int.max
    for run in message.body where budget > 0 {
        let value = String(run.text.prefix(budget))
        budget -= value.count
        var part = AttributedString(value)
        var font = Font.system(compact ? .subheadline : .body, design: run.code ? .monospaced : .default)
        if run.bold { font = font.bold() }
        if run.italic { font = font.italic() }
        part.font = font
        if run.strike { part.strikethroughStyle = .single }
        if !compact, let url = run.link { part.link = url; part.underlineStyle = .single }
        text.append(part)
    }
    if text.characters.isEmpty { return Text("Attachment").italic() }
    return Text(text)
}

private struct Retry: View {
    let error: String
    let action: @MainActor () async -> Void
    var body: some View {
        VStack(alignment: .leading) {
            Text(error).font(.subheadline).foregroundStyle(.red)
            Button("Try again") { Task { await action() } }.frame(minHeight: 44)
        }
    }
}

private struct ThreadView: View {
    let workspace: Workspace
    let chat: Conversation
    @State private var discard = false
    private var draft: Binding<String> {
        Binding(get: { workspace.drafts[chat.id] ?? "" }, set: { workspace.drafts[chat.id] = $0 })
    }

    var body: some View {
        let page = workspace.window(chat.id)
        let outgoing = workspace.outgoing[chat.id]
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0) {
                    if let error = page.error {
                        Retry(error: error) { await workspace.load(chat.id, refresh: true) }
                    } else if page.loading {
                        ProgressView().frame(maxWidth: .infinity).padding()
                    } else if !page.oldest {
                        Button("Load earlier messages") {
                            Task { await workspace.load(chat.id, older: true) }
                        }.frame(maxWidth: .infinity, minHeight: 44)
                    }
                    ForEach(page.rows) { message in
                        VStack(alignment: .leading, spacing: 6) {
                            HStack(alignment: .firstTextBaseline) {
                                Text(message.sender).font(.subheadline.weight(.semibold))
                                if message.unread { Image(systemName: "circle.fill").font(.caption2).accessibilityLabel("Unread") }
                                Spacer()
                                Text(message.sent, format: .dateTime.month().day().hour().minute()).font(.caption).foregroundStyle(.secondary)
                            }
                            formatted(message).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
                        }.padding(.vertical, 14).id(message.id)
                        Divider()
                    }
                    if let outgoing {
                        VStack(alignment: .leading, spacing: 8) {
                            Text(outgoing.text).textSelection(.enabled)
                            if let error = outgoing.error {
                                Text(error).foregroundStyle(.red).font(.subheadline)
                                HStack {
                                    Button("Edit again") { workspace.recover(chat.id) }.disabled(!draft.wrappedValue.isEmpty)
                                    Button("Discard", role: .destructive) { discard = true }
                                }.buttonStyle(.bordered)
                            } else { ProgressView("Sending…").font(.caption) }
                        }.padding(.vertical).id(outgoing.id)
                    }
                }.frame(maxWidth: 720).padding(.horizontal).frame(maxWidth: .infinity)
            }
            .defaultScrollAnchor(.bottom).scrollDismissesKeyboard(.interactively)
            .onChange(of: outgoing?.id) { _, id in if let id { reader.scrollTo(id, anchor: .bottom) } }
            .refreshable { await workspace.load(chat.id, refresh: true) }
            .safeAreaInset(edge: .bottom) {
                HStack(alignment: .bottom, spacing: 10) {
                    TextField("Reply", text: draft, axis: .vertical).lineLimit(1...6).textFieldStyle(.roundedBorder)
                        .padding(.vertical, 6)
                    Button { Task { await workspace.send(in: chat) } } label: {
                        Image(systemName: "arrow.up.circle.fill").font(.title).frame(width: 44, height: 44)
                    }
                    .disabled(outgoing != nil || !page.rows.contains { $0.chat == chat } || draft.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .accessibilityLabel("Send reply")
                }.padding(.horizontal).padding(.vertical, 6).background(.bar)
            }
        }
        .navigationTitle(chat.title).navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack {
                    if let channel = chat.channel { Text("#\(channel)").font(.caption).foregroundStyle(.secondary) }
                    Text(chat.title).font(.headline).lineLimit(1)
                }
            }
            ToolbarItem(placement: .topBarTrailing) {
                Menu {
                    Button("Mark loaded messages as read") { Task { await workspace.markRead(chat.id) } }
                        .disabled(!page.rows.contains(where: \.unread))
                    Button("Refresh") { Task { await workspace.load(chat.id, refresh: true) } }.disabled(page.loading)
                } label: { Label("Conversation actions", systemImage: "ellipsis.circle") }
            }
        }
        .task(id: workspace.revision) { await workspace.load(chat.id) }
        .confirmationDialog("Discard this reply?", isPresented: $discard, titleVisibility: .visible) {
            Button("Discard", role: .destructive) { workspace.recover(chat.id, discard: true) }
        }
    }
}
