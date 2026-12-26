import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

public enum ClientError: Error, LocalizedError {
    case address, unsupported, credentials, invalidData, rejected, network

    public var errorDescription: String? {
        switch self {
        case .address: "Enter your organization’s HTTPS address without a path."
        case .unsupported: "This version of Zurill requires a Zulip server with feature level 334 or later."
        case .credentials: "Check the organization, email address and API key."
        case .invalidData: "Zulip returned an unexpected response."
        case .rejected: "Zulip declined this request. Check your permissions."
        case .network: "Couldn’t reach Zulip. Check your connection."
        }
    }
}

public struct Credentials: Sendable {
    public let origin: URL
    let authorization: String

    public init(address: String, email: String, key: String) throws {
        let address = address.trimmingCharacters(in: .whitespacesAndNewlines)
        let raw = address.contains("://") ? address : "https://" + address
        guard !raw.contains(where: { "@\\%?#".contains($0) || $0.isWhitespace || $0.isNewline }),
              var parts = URLComponents(string: raw), parts.scheme?.lowercased() == "https",
              let host = parts.host, !host.isEmpty, parts.user == nil, parts.password == nil,
              parts.path.isEmpty || parts.path == "/", (1...65535).contains(parts.port ?? 443) else { throw ClientError.address }
        parts.scheme = "https"
        parts.host = host.lowercased()
        parts.path = ""
        guard let origin = parts.url else { throw ClientError.address }
        self.origin = origin
        let email = email.trimmingCharacters(in: .whitespacesAndNewlines)
        let key = key.trimmingCharacters(in: .whitespacesAndNewlines)
        guard email.contains("@"), !email.contains(":"), !email.contains(where: \.isWhitespace),
              !key.isEmpty, !key.contains(where: \.isWhitespace) else { throw ClientError.credentials }
        authorization = "Basic " + Data("\(email):\(key)".utf8).base64EncodedString()
    }
}

protocol Service: Sendable {
    func page(chat: Destination?, before: Int?) async throws -> MessagePage
    func send(chat: Conversation, text: String, requestID: UUID) async throws -> Int
    func markRead(_ ids: [Int]) async throws
}

private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

struct Zulip: Service {
    typealias Transport = @Sendable (URLRequest) async throws -> (Data, Int)
    let credentials: Credentials
    let user: Int
    let transport: Transport

    static func live() -> Transport {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 30
        let session = URLSession(configuration: config)
        return { request in
            let (data, response) = try await session.data(for: request, delegate: NoRedirect())
            guard let http = response as? HTTPURLResponse, http.url == request.url else { throw ClientError.invalidData }
            return (data, http.statusCode)
        }
    }

    static func connect(_ credentials: Credentials, expectedUser: Int?, transport: @escaping Transport) async throws -> (Profile, Self) {
        struct Settings: Decodable { let is_incompatible: Bool?; let zulip_feature_level: Int }
        let api = Zulip(credentials: credentials, user: 0, transport: transport)
        let settings = try await api.request("server_settings", publicRequest: true)
        let info = try JSONDecoder().decode(Settings.self, from: settings)
        guard info.is_incompatible != true, info.zulip_feature_level >= 334 else { throw ClientError.unsupported }
        let data = try await api.request("users/me")
        let profile = try JSONDecoder().decode(Profile.self, from: data)
        guard profile.userID > 0, expectedUser == nil || expectedUser == profile.userID else { throw ClientError.credentials }
        return (profile, Zulip(credentials: credentials, user: profile.userID, transport: transport))
    }

    private func request(_ path: String, query: [String: String] = [:], form: [String: String]? = nil,
                         requestID: UUID? = nil, publicRequest: Bool = false) async throws -> Data {
        struct Status: Decodable { let result: String; let ignored_parameters_unsupported: [String]? }
        func encode(_ fields: [String: String]) -> String {
            var parts = URLComponents()
            parts.queryItems = fields.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
            return (parts.percentEncodedQuery ?? "").replacingOccurrences(of: "+", with: "%2B")
        }
        var url = credentials.origin.appendingPathComponent("api/v1/" + path)
        if !query.isEmpty {
            guard var components = URLComponents(url: url, resolvingAgainstBaseURL: false) else { throw ClientError.address }
            components.percentEncodedQuery = encode(query)
            guard let built = components.url else { throw ClientError.address }
            url = built
        }
        var request = URLRequest(url: url)
        request.setValue("Zurill-iOS/0.1", forHTTPHeaderField: "User-Agent")
        if !publicRequest { request.setValue(credentials.authorization, forHTTPHeaderField: "Authorization") }
        if let form {
            request.httpMethod = "POST"
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            request.setValue(requestID?.uuidString, forHTTPHeaderField: "Idempotency-Key")
            request.httpBody = Data(encode(form).utf8)
        }
        try Task.checkCancellation()
        let (data, code): (Data, Int)
        do { (data, code) = try await transport(request) }
        catch { try Task.checkCancellation(); throw ClientError.network }
        try Task.checkCancellation()
        if code == 401 { throw ClientError.credentials }
        if (400..<500).contains(code) { throw ClientError.rejected }
        guard code == 200 else { throw ClientError.network }
        guard data.count <= 16_000_000, let status = try? JSONDecoder().decode(Status.self, from: data),
              status.result == "success", status.ignored_parameters_unsupported?.isEmpty != false else { throw ClientError.invalidData }
        return data
    }

    private func others(_ participants: [Int]) throws -> [Int] {
        guard participants.contains(user), participants.allSatisfy({ $0 > 0 }),
              Array(Set(participants)).sorted() == participants else { throw ClientError.invalidData }
        return participants.count == 1 ? [user] : participants.filter { $0 != user }
    }

    func page(chat: Destination?, before: Int?) async throws -> MessagePage {
        var terms: [[String: Any]] = []
        switch chat {
        case .topic(let id, let topic):
            terms = [["operator": "channel", "operand": id], ["operator": "topic", "operand": topic]]
        case .direct(let ids): terms = [["operator": "dm", "operand": try others(ids)]]
        case nil: break
        }
        let narrow = String(decoding: try JSONSerialization.data(withJSONObject: terms), as: UTF8.self)
        let data = try await request("messages", query: ["anchor": before.map(String.init) ?? "newest", "num_before": "50",
            "num_after": "0", "include_anchor": before == nil ? "true" : "false", "allow_empty_topic_name": "true",
            "apply_markdown": "true", "narrow": narrow])
        return try MessagePage.parse(data, user: user, destination: chat, before: before)
    }

    func send(chat: Conversation, text: String, requestID: UUID) async throws -> Int {
        struct Receipt: Decodable { let id: Int }
        var fields = ["content": text, "read_by_sender": "true"]
        switch chat.id {
        case .topic(let id, let name):
            fields["type"] = "channel"
            fields["to"] = String(id)
            fields["topic"] = name
        case .direct(let ids):
            fields["type"] = "direct"
            fields["to"] = String(decoding: try JSONEncoder().encode(others(ids)), as: UTF8.self)
        }
        let data = try await request("messages", form: fields, requestID: requestID)
        let id = try JSONDecoder().decode(Receipt.self, from: data).id
        guard id > 0 else { throw ClientError.invalidData }
        return id
    }

    func markRead(_ ids: [Int]) async throws {
        struct Flags: Decodable { let ignored_because_not_subscribed_channels: [Int]? }
        let messages = String(decoding: try JSONEncoder().encode(ids), as: UTF8.self)
        let data = try await request("messages/flags", form: ["op": "add", "flag": "read", "messages": messages])
        let flags = try JSONDecoder().decode(Flags.self, from: data)
        guard flags.ignored_because_not_subscribed_channels?.isEmpty != false else { throw ClientError.rejected }
    }
}
