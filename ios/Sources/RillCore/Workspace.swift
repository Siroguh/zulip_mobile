import Foundation
import Observation

private actor Demo: Service {
    private var rows: [Message]
    private let me: Profile

    init(me: Profile, rows: [Message]) {
        self.me = me
        self.rows = rows
    }

    func page(chat: Destination?, before: Int?) -> MessagePage {
        let matches = rows.filter { (chat == nil || $0.chat.id == chat) && $0.id < (before ?? Int.max) }
        return MessagePage(rows: Array(matches.suffix(50)), oldest: matches.count <= 50)
    }

    func send(chat: Conversation, text: String, requestID: UUID) -> Int {
        let id = (rows.last?.id ?? 0) + 1
        rows.append(Message(id: id, chat: chat, sender: me.fullName, sent: Date(), body: [Run(text: text)], unread: false))
        return id
    }

    func markRead(_ ids: [Int]) {
        let marked = Set(ids)
        rows = rows.map { marked.contains($0.id) ? $0.read : $0 }
    }
}

private extension Message {
    var read: Self { Self(id: id, chat: chat, sender: sender, sent: sent, body: body, unread: false) }
}

public struct Summary: Identifiable, Sendable {
    public var id: Destination { latest.chat.id }
    public let latest: Message
    public let unread: Int
}

public struct Window: Sendable {
    public private(set) var rows: [Message] = []
    public fileprivate(set) var oldest = false
    public fileprivate(set) var loading = false
    public fileprivate(set) var error: String?
    fileprivate var loaded = false
    private var sentDuringLoad: [Message] = []
    private var readDuringLoad: Set<Int> = []

    fileprivate init(rows: [Message] = []) { self.rows = rows }

    fileprivate mutating func begin() {
        sentDuringLoad = []
        readDuringLoad = []
        loading = true
        error = nil
    }

    fileprivate mutating func update(_ page: MessagePage, older: Bool) {
        let incoming = Set(page.rows.map(\.id))
        rows = older ? page.rows + rows.filter { !incoming.contains($0.id) } : page.rows
        oldest = page.oldest
        loaded = true
        loading = false
        for row in sentDuringLoad { append(row) }
        mark(readDuringLoad)
        sentDuringLoad = []
        readDuringLoad = []
    }

    fileprivate mutating func append(_ row: Message) {
        if loading { sentDuringLoad.append(row) }
        if !rows.contains(where: { $0.id == row.id }) {
            rows.append(row)
            rows.sort { $0.id < $1.id }
        }
    }

    fileprivate mutating func mark(_ ids: Set<Int>) {
        if loading { readDuringLoad.formUnion(ids) }
        for i in rows.indices where ids.contains(rows[i].id) { rows[i] = rows[i].read }
    }
}

public struct Outgoing: Identifiable, Sendable {
    public let id = UUID()
    public let text: String
    public fileprivate(set) var error: String?
}

@MainActor @Observable public final class Workspace {
    public let me: Profile
    public let organization: String
    public let demo: Bool
    private let api: any Service
    private var windows: [Destination?: Window] = [:]
    @ObservationIgnored private var loads: [Destination?: Task<Void, Never>] = [:]
    @ObservationIgnored private var preparing: Destination?
    public private(set) var revision = 0
    private var opened: [Destination] = []
    public var selected: Destination?
    private var closed = false
    private var reading = Set<Int>()
    public private(set) var outgoing: [Destination: Outgoing] = [:]
    public var drafts: [Destination: String] = [:]
    public private(set) var summaries: [Summary] = []
    public private(set) var revoked = false

    init(me: Profile, organization: String, api: any Service, demo: Bool = false) {
        self.me = me
        self.api = api
        self.organization = organization
        self.demo = demo
    }

    public static func connect(_ credentials: Credentials, expectedUser: Int? = nil) async throws -> Workspace {
        let (me, api) = try await Zulip.connect(credentials, expectedUser: expectedUser, transport: Zulip.live())
        return Workspace(me: me, organization: credentials.origin.host ?? credentials.origin.absoluteString, api: api)
    }

    public static func sample(profile: Data, messages: Data) async throws -> Workspace {
        let me = try JSONDecoder().decode(Profile.self, from: profile)
        let page = try await Task.detached { try MessagePage.parse(messages, user: me.userID) }.value
        return Workspace(me: me, organization: "Northstar · Demo", api: Demo(me: me, rows: page.rows), demo: true)
    }

    public func window(_ destination: Destination? = nil) -> Window {
        var result = windows[destination] ?? Window()
        if let destination, !result.loaded, result.error == nil {
            let loading = result.loading
            result = Window(rows: windows[nil]?.rows.filter { $0.chat.id == destination } ?? [])
            result.loading = loading
        }
        if !reading.isEmpty { result.mark(reading) }
        return result
    }

    private func index() {
        let groups = Dictionary(grouping: window().rows, by: { $0.chat.id })
        summaries = groups.compactMap { _, rows in
            guard let last = rows.last else { return nil }
            return Summary(latest: last, unread: rows.filter(\.unread).count)
        }.sorted { $0.latest.id > $1.latest.id }
    }

    private func touch(_ key: Destination) {
        opened.removeAll { $0 == key }
        opened.append(key)
        while opened.count > 20, let victim = opened.first(where: { $0 != key && $0 != selected && windows[$0]?.loading != true && outgoing[$0] == nil }) {
            opened.removeAll { $0 == victim }
            windows[victim] = nil
        }
    }

    public func load(_ key: Destination? = nil, older: Bool = false, refresh: Bool = false) async {
        guard !closed, !Task.isCancelled else { return }
        if let active = loads[key] { await active.value; return }
        if let key { touch(key) }
        let current = windows[key] ?? Window()
        guard !current.loaded || refresh || (older && !current.oldest) else { return }
        let anchor = older && current.loaded ? current.rows.first?.id : nil
        windows[key, default: Window()].begin()
        // A visible row and an opened chat share one request, even as the row leaves the screen.
        let task = Task { await fetch(key, anchor: anchor, refresh: refresh) }
        loads[key] = task
        await task.value
    }

    public func prepare(_ key: Destination) async {
        guard !demo, !closed, windows[key] == nil else { return }
        do { try await Task.sleep(for: .milliseconds(220)) } catch { return }
        while let preparing, let previous = loads[preparing] {
            await previous.value
            if Task.isCancelled { return }
        }
        guard !closed, !Task.isCancelled, windows[key] == nil else { return }
        preparing = key
        await load(key)
        if preparing == key { preparing = nil }
    }

    private func fetch(_ key: Destination?, anchor: Int?, refresh: Bool) async {
        defer { windows[key]?.loading = false; loads[key] = nil }
        do {
            let page = try await api.page(chat: key, before: anchor)
            guard !closed else { return }
            windows[key]?.update(page, older: anchor != nil)
            if key == nil {
                index()
                // A fresh list can move or delete a message. Revalidate each thread on its next visit.
                if refresh {
                    for chat in opened where windows[chat]?.loading != true && outgoing[chat] == nil { windows[chat] = nil }
                    revision += 1
                }
            }
        } catch {
            guard !closed, !Task.isCancelled else { return }
            if error as? ClientError == .credentials { revoke(); return }
            if error as? ClientError == .rejected {
                windows[key] = Window()
                if key == nil { index() }
            }
            windows[key]?.error = (error as? ClientError ?? .invalidData).localizedDescription
        }
    }

    public func send(in chat: Conversation) async {
        let key = chat.id
        guard !closed, outgoing[key] == nil, let text = drafts[key], !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              window(key).rows.contains(where: { $0.chat == chat }) else { return }
        let attempt = Outgoing(text: text)
        drafts[key] = nil
        outgoing[key] = attempt
        do {
            let id = try await api.send(chat: chat, text: text, requestID: attempt.id)
            guard !closed else { return }
            let row = Message(id: id, chat: chat, sender: me.fullName, sent: Date(), body: [Run(text: text)], unread: false)
            windows[nil]?.append(row)
            windows[key]?.append(row)
            outgoing[key] = nil
            index()
        } catch {
            guard !closed else { return }
            if error as? ClientError == .credentials { revoke(); return }
            outgoing[key]?.error = error as? ClientError == .rejected ? "Zulip declined this message." :
                "Delivery uncertain. Refresh and check the conversation before sending again."
        }
    }

    public func recover(_ key: Destination, discard: Bool = false) {
        guard let attempt = outgoing[key], attempt.error != nil else { return }
        if !discard {
            guard drafts[key, default: ""].isEmpty else { return }
            drafts[key] = attempt.text
        }
        outgoing[key] = nil
    }

    public func markRead(_ key: Destination) async {
        let ids = Set(window(key).rows.filter(\.unread).map(\.id))
        guard !closed, !ids.isEmpty, ids.isDisjoint(with: reading) else { return }
        reading.formUnion(ids)
        index()
        defer { reading.subtract(ids); index() }
        do {
            try await api.markRead(ids.sorted())
            guard !closed else { return }
            windows[key]?.mark(ids)
            windows[nil]?.mark(ids)
        } catch {
            if error as? ClientError == .credentials { revoke(); return }
            windows[key]?.error = "Couldn’t mark these messages as read."
        }
    }

    private func revoke() {
        close()
        revoked = true
    }

    public func close() {
        closed = true
        for task in loads.values { task.cancel() }
        loads.removeAll()
        drafts.removeAll()
        windows.removeAll()
        selected = nil
        summaries.removeAll()
        outgoing.removeAll()
    }
}
