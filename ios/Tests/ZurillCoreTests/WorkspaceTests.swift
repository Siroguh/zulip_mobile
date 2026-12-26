import Foundation
import Testing
@testable import ZurillCore

private actor Server: Service {
    let rows: [Message]
    private(set) var requests = 0
    private(set) var attempts = 0
    private var delayed = false
    private var waiting: CheckedContinuation<Void, Never>?
    private var started: CheckedContinuation<Void, Never>?
    private var failure: ClientError?

    init(_ rows: [Message]) { self.rows = rows }
    func fail(_ error: ClientError?) { failure = error }
    func delayNext() { delayed = true }
    func waitForRequest() async {
        if waiting == nil { await withCheckedContinuation { started = $0 } }
    }
    func release() { waiting?.resume(); waiting = nil }
    func checkpoint() async throws {
        if delayed {
            delayed = false
            await withCheckedContinuation { continuation in
                waiting = continuation
                started?.resume()
                started = nil
            }
        }
        if let failure { throw failure }
    }

    func page(chat: Destination?, before: Int?) async throws -> MessagePage {
        requests += 1
        try await checkpoint()
        let matches = rows.filter { (chat == nil || $0.chat.id == chat) && $0.id < (before ?? Int.max) }
        let count = chat == nil ? 50 : 2
        return MessagePage(rows: Array(matches.suffix(count)), oldest: matches.count <= count)
    }

    func send(chat: Conversation, text: String, requestID: UUID) async throws -> Int {
        attempts += 1
        try await checkpoint()
        return 114
    }

    func markRead(_ ids: [Int]) async throws { try await checkpoint() }
}

@MainActor private func setup() async throws -> (Workspace, Server, Conversation) {
    let rows = try MessagePage.parse(fixture("messages"), user: 1).rows
    let server = Server(rows)
    let profile = try JSONDecoder().decode(Profile.self, from: fixture("profile"))
    let workspace = Workspace(me: profile, organization: "Test", api: server)
    await workspace.load()
    let chat = try #require(workspace.summaries.first?.latest.chat)
    return (workspace, server, chat)
}

@Test @MainActor func demoReadingAndDraftIsolation() async throws {
    let workspace = try await Workspace.sample(profile: fixture("profile"), messages: fixture("messages"))
    await workspace.load()
    #expect(workspace.demo)
    #expect(workspace.summaries.count == 10)
    #expect(workspace.summaries.first?.unread == 2)
    let chat = try #require(workspace.summaries.first?.latest.chat)
    let direct = try #require(workspace.summaries.first { $0.id.isDirect }?.latest.chat)
    workspace.drafts[direct.id] = "private"
    await workspace.load(chat.id)
    #expect(workspace.window(chat.id).rows.map(\.id) == [108, 109, 111, 113])
    await workspace.markRead(chat.id)
    workspace.drafts[chat.id] = "Reply"
    await workspace.send(in: chat)
    await workspace.load(refresh: true)
    #expect(workspace.summaries.first?.latest.id == 114)
    #expect(workspace.summaries.first?.unread == 0)
    #expect(workspace.drafts == [direct.id: "private"])
    workspace.close()
    #expect(workspace.drafts.isEmpty && workspace.window().rows.isEmpty)
}

@Test @MainActor func coalescedLoadsAndHistory() async throws {
    let (workspace, server, chat) = try await setup()
    await server.delayNext()
    let active = Task { await workspace.load(chat.id) }
    await server.waitForRequest()
    #expect(workspace.window(chat.id).rows.count == 4)
    let second = Task { await workspace.load(chat.id) }
    await server.release()
    await active.value
    await second.value
    #expect(workspace.window(chat.id).rows.map(\.id) == [111, 113])
    await workspace.load(chat.id, older: true)
    for _ in 0..<10 { await workspace.load(chat.id) }
    #expect(await server.requests == 3)
    #expect(workspace.window(chat.id).oldest)
    #expect(workspace.window(chat.id).rows.map(\.id) == [108, 109, 111, 113])
}

@Test @MainActor func delayedRefreshKeepsConfirmedReadsAndReplies() async throws {
    let (workspace, server, chat) = try await setup()
    await workspace.load(chat.id)
    await server.delayNext()
    let refresh = Task { await workspace.load(chat.id, refresh: true) }
    await server.waitForRequest()
    workspace.drafts[chat.id] = "Reply"
    await workspace.send(in: chat)
    await workspace.markRead(chat.id)
    await server.release()
    await refresh.value
    #expect(workspace.window(chat.id).rows.map(\.id) == [111, 113, 114])
    #expect(workspace.window(chat.id).rows.filter(\.unread).isEmpty)
}

@Test @MainActor func uncertainDeliveryDoesNotResendOrReplaceNewerDraft() async throws {
    let (workspace, server, chat) = try await setup()
    await workspace.load(chat.id)
    await server.delayNext()
    workspace.drafts[chat.id] = "First"
    let send = Task { await workspace.send(in: chat) }
    await server.waitForRequest()
    #expect(workspace.outgoing[chat.id]?.text == "First")
    #expect(workspace.drafts[chat.id] == nil)
    workspace.drafts[chat.id] = "Next"
    await workspace.send(in: chat)
    await server.fail(.network)
    await server.release()
    await send.value
    workspace.recover(chat.id)
    #expect(workspace.outgoing[chat.id]?.error != nil)
    #expect(workspace.drafts[chat.id] == "Next")
    workspace.drafts[chat.id] = nil
    workspace.recover(chat.id)
    #expect(workspace.drafts[chat.id] == "First")
    #expect(await server.attempts == 1)
}

@Test @MainActor func failedReadRollsBackAndRevocationDropsHistory() async throws {
    let (workspace, server, chat) = try await setup()
    await workspace.load(chat.id)
    await server.delayNext()
    let check = Task { await workspace.markRead(chat.id) }
    await server.waitForRequest()
    #expect(workspace.summaries.first?.unread == 0)
    await server.fail(.rejected)
    await server.release()
    await check.value
    #expect(workspace.summaries.first?.unread == 2)
    #expect(workspace.window(chat.id).error != nil)
    await server.fail(.credentials)
    await workspace.load(refresh: true)
    #expect(workspace.revoked)
    #expect(workspace.summaries.isEmpty && workspace.window(chat.id).rows.isEmpty)
}
