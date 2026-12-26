import Foundation
import SwiftSoup

public struct Profile: Decodable, Sendable {
    public let userID: Int
    public let fullName: String
    enum CodingKeys: String, CodingKey { case userID = "user_id", fullName = "full_name" }
}

public enum Destination: Hashable, Sendable {
    case topic(channel: Int, name: String)
    case direct([Int])

    public var isDirect: Bool {
        if case .direct = self { return true }
        return false
    }
}

public struct Conversation: Identifiable, Hashable, Sendable {
    public let id: Destination
    public let title: String
    public let channel: String?
}

public struct Message: Identifiable, Sendable {
    public let id: Int
    public let chat: Conversation
    public let sender: String
    public let sent: Date
    public let body: [Run]
    public let unread: Bool
    public var text: String { body.map(\.text).joined() }
}

public struct Run: Sendable, Equatable {
    public var text: String
    public var bold = false
    public var italic = false
    public var code = false
    public var strike = false
    public var link: URL?

    // Parse as a document, never load a web view, external stylesheets or image sources.
    static func parse(_ html: String) throws -> [Run] {
        guard html.utf8.count <= 1_000_000, let root = try SwiftSoup.parseBodyFragment(html).body() else {
            throw ClientError.invalidData
        }
        var result: [Run] = []
        func line() {
            if let last = result.last, !last.text.hasSuffix("\n") { result.append(Run(text: "\n")) }
        }
        func visit(_ node: Node, _ parent: Run, _ depth: Int) throws {
            guard depth < 96, result.count < 20_000 else { throw ClientError.invalidData }
            var run = parent
            if let text = node as? TextNode {
                run.text = text.getWholeText()
                if !run.code && run.text.allSatisfy(\.isWhitespace) && (result.isEmpty || result.last?.text.hasSuffix("\n") == true) { return }
                result.append(run)
                return
            }
            guard let element = node as? Element else { return }
            let tag = element.tagName()
            if ["script", "style", "iframe", "object", "template"].contains(tag) || element.hasClass("katex-html") ||
                element.hasClass("message_inline_image") || element.hasAttr("hidden") { return }
            if try element.attr("aria-hidden") == "true" { return }
            if element.hasClass("spoiler-block") || element.hasClass("spoiler") || element.hasClass("spoiler-content") {
                result.append(Run(text: "[Spoiler]"))
                return
            }
            let block = ["p", "div", "pre", "li", "blockquote", "tr", "h1", "h2", "h3"].contains(tag)
            if block { line() }
            switch tag {
            case "br": result.append(Run(text: "\n")); return
            case "strong", "b", "th", "h1", "h2", "h3": run.bold = true
            case "em", "i", "blockquote": run.italic = true
            case "code", "pre": run.code = true
            case "s", "del", "strike": run.strike = true
            case "li": result.append(Run(text: "• "))
            case "a":
                if let url = URL(string: try element.attr("href")), url.scheme?.lowercased() == "https",
                   url.host != nil, url.user == nil, url.password == nil { run.link = url }
            case "img":
                run.text = try element.attr("alt")
                if !run.text.isEmpty { result.append(run) }
                return
            case "math":
                run.code = true
                run.text = try element.select("annotation").first()?.text() ?? element.text()
                result.append(run)
                return
            default: break
            }
            if element.hasClass("user-mention") || element.hasClass("user-group-mention") { run.bold = true }
            for child in element.getChildNodes() { try visit(child, run, depth + 1) }
            if tag == "th" || tag == "td" { result.append(Run(text: "\t")) }
            if block { line() }
        }
        try visit(root, Run(text: ""), 0)
        while result.last?.text.allSatisfy(\.isWhitespace) == true { result.removeLast() }
        return result
    }
}

struct MessagePage: Sendable {
    let rows: [Message]
    let oldest: Bool

    static func parse(_ data: Data, user: Int, destination: Destination? = nil, before: Int? = nil) throws -> Self {
        let page = try JSONDecoder().decode(WirePage.self, from: data)
        guard page.result == "success", page.ignored_parameters_unsupported?.isEmpty != false else { throw ClientError.invalidData }
        var seen = Set<Int>()
        let messages = try page.messages.map { wire in
            let message = try wire.message(user: user)
            guard seen.insert(message.id).inserted, message.id < (before ?? Int.max),
                  destination == nil || destination == message.chat.id else { throw ClientError.invalidData }
            return message
        }
        return Self(rows: messages.sorted { $0.id < $1.id }, oldest: page.found_oldest || messages.isEmpty)
    }
}

private struct WirePage: Decodable {
    let result: String
    let messages: [WireMessage]
    let found_oldest: Bool
    let ignored_parameters_unsupported: [String]?
}

private struct WireMessage: Decodable {
    struct Person: Decodable { let id: Int; let full_name: String }
    enum Recipient: Decodable {
        case channel(String), people([Person])
        init(from decoder: Decoder) throws {
            let value = try decoder.singleValueContainer()
            if let name = try? value.decode(String.self) { self = .channel(name) }
            else { self = .people(try value.decode([Person].self)) }
        }
    }
    let id, sender_id, timestamp: Int
    let type, sender_full_name, content: String
    let display_recipient: Recipient
    let flags: [String]
    let stream_id: Int?
    let subject: String?

    func message(user: Int) throws -> Message {
        guard id > 0, sender_id > 0, timestamp > 0 else { throw ClientError.invalidData }
        let chat: Conversation
        switch (type, display_recipient) {
        case ("stream", .channel(let channel)):
            guard let stream_id, stream_id > 0, let subject else { throw ClientError.invalidData }
            chat = Conversation(id: .topic(channel: stream_id, name: subject), title: subject.isEmpty ? "No topic" : subject, channel: channel)
        case ("private", .people(let people)):
            let ids = people.map(\.id).sorted()
            guard ids.contains(user), ids.contains(sender_id), ids.allSatisfy({ $0 > 0 }), Set(ids).count == ids.count else {
                throw ClientError.invalidData
            }
            let names = people.filter { $0.id != user }.sorted { $0.id < $1.id }.map(\.full_name)
            chat = Conversation(id: .direct(ids), title: names.isEmpty ? "You" : names.joined(separator: ", "), channel: nil)
        default: throw ClientError.invalidData
        }
        return Message(id: id, chat: chat, sender: sender_full_name, sent: Date(timeIntervalSince1970: Double(timestamp)),
                       body: flags.contains("collapsed") ? [Run(text: "[Collapsed message]")] : try Run.parse(content),
                       unread: !flags.contains("read"))
    }
}
