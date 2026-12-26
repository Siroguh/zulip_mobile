import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
import Testing
@testable import ZurillCore

func fixture(_ name: String) throws -> Data {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
    return try Data(contentsOf: root.appendingPathComponent("shared/fixtures/\(name).json"))
}

private func credentials(_ address: String = "office.example.org") throws -> Credentials {
    try Credentials(address: address, email: "alex@example.org", key: "test-key")
}

@Test func credentialBoundary() throws {
    #expect(try credentials(" OFFICE.Example.org/ ").origin.absoluteString == "https://office.example.org")
    for bad in ["http://office.example.org", "a@b", "example.org/path", "a\\b", "a?b", "a#b", "", "x:88888"] {
        #expect(throws: ClientError.self) { try credentials(bad) }
    }
}

@Test func discoveryAndAccountVerification() async throws {
    let transport: Zulip.Transport = { request in
        #expect(request.url?.host == "office.example.org")
        let auth = request.value(forHTTPHeaderField: "Authorization")
        if request.url?.path == "/api/v1/server_settings" {
            #expect(auth == nil)
            return (try fixture("server-settings"), 200)
        }
        #expect(request.url?.path == "/api/v1/users/me")
        #expect(auth?.hasPrefix("Basic ") == true)
        return (try fixture("profile"), 200)
    }
    let (me, _) = try await Zulip.connect(credentials(), expectedUser: nil, transport: transport)
    #expect(me.userID == 1)
    await #expect(throws: ClientError.credentials) { try await Zulip.connect(credentials(), expectedUser: 3, transport: transport) }
    await #expect(throws: ClientError.network) {
        try await Zulip.connect(credentials(), expectedUser: nil) { _ in (Data(), 302) }
    }
}

@Test func textFormattingAndPrivacy() throws {
    let runs = try Run.parse("<p><b>A &amp; B</b> <em>yes</em></p><pre>  code\nnext</pre><div class='spoiler-block'>secret</div><script>hidden</script><a href='javascript:x'>unsafe</a><a href='https://example.org'>OK</a>")
    #expect(runs.contains { $0.bold && $0.text == "A & B" })
    #expect(runs.contains { $0.italic && $0.text == "yes" })
    #expect(runs.contains { $0.code && $0.text == "  code\nnext" })
    #expect(runs.compactMap(\.link).map(\.host) == ["example.org"])
    #expect(!runs.contains { $0.text.contains("secret") || $0.text.contains("hidden") })
}

@Test func demoRowsAndWrongNarrow() throws {
    let data = try fixture("messages")
    let rows = try MessagePage.parse(data, user: 1).rows
    #expect(rows.count == 13)
    #expect(rows.filter(\.unread).count == 4)
    #expect(rows[4].chat.id == .direct([1, 4, 5]))
    #expect(rows[11].chat.id == .direct([1, 3]))
    #expect(rows[1].chat.id == .topic(channel: 60, name: ""))
    #expect(throws: ClientError.self) { try MessagePage.parse(data, user: 1, destination: .direct([1, 3])) }
    #expect(throws: ClientError.self) { try MessagePage.parse(data, user: 9) }
    #expect(throws: ClientError.self) { try MessagePage.parse(data, user: 1, before: 113) }
}

@Test func exactRecipientsAndNoUnscopedSend() async throws {
    let chat = try MessagePage.parse(fixture("messages"), user: 1).rows[4].chat
    let requestID = UUID()
    let api = Zulip(credentials: try credentials(), user: 1) { request in
        #expect(request.httpMethod == "POST")
        #expect(request.url?.absoluteString == "https://office.example.org/api/v1/messages")
        #expect(request.value(forHTTPHeaderField: "Idempotency-Key") == requestID.uuidString)
        var fields = URLComponents()
        fields.percentEncodedQuery = String(decoding: request.httpBody ?? Data(), as: UTF8.self)
        let values = Dictionary(uniqueKeysWithValues: (fields.queryItems ?? []).map { ($0.name, $0.value ?? "") })
        #expect(values == ["type": "direct", "to": "[4,5]", "read_by_sender": "true", "content": " + & test\n"])
        return (try fixture("message-sent"), 200)
    }
    let sent = try await api.send(chat: chat, text: " + & test\n", requestID: requestID)
    #expect(sent == 114)
    let foreign = Conversation(id: .direct([4, 5]), title: "", channel: nil)
    await #expect(throws: ClientError.invalidData) { try await api.send(chat: foreign, text: "test", requestID: UUID()) }
    let skipped = Zulip(credentials: try credentials(), user: 1) { _ in (try fixture("flag-skipped"), 200) }
    await #expect(throws: ClientError.rejected) { try await skipped.markRead([111]) }
}
