import Foundation

struct GroupSummary: Encodable {
    var memberCount: Int
    var joins = 0
    var incomingTextLines = 0
    var possibleMentions = 0
    var lines: [String]?
}

// This is text evidence only. Even a perfect match cannot prove a native @.
func mentions(_ text: String, alias: String) -> Bool {
    guard !alias.isEmpty else { return false }
    let escaped = NSRegularExpression.escapedPattern(for: alias)
    return text.range(of: #"(?:^|\s)[@＠]"# + escaped + #"(?=$|[\s，。！？、,!?：:])"#,
                      options: .regularExpression) != nil
}

extension Frame {
    func group(_ name: String, alias: String, showText: Bool = false) throws -> GroupSummary {
        let target = name.filter { !$0.isWhitespace }
        let headers = lines.filter { (45...102).contains($0.y) && (395...605).contains($0.x) }
        guard !target.isEmpty, headers.count == 1,
              let match = headers[0].compact.wholeMatch(of: #/(.+)[(（]([0-9]{1,4})[)）]/#),
              match.1 == target, let n = Int(match.2), n > 1,
              !lines.contains(where: { $0.y > 895 && $0.compact == "通讯录" })
        else { throw CheckError.wrongPage }
        var result = GroupSummary(memberCount: n, lines: showText ? [] : nil)
        for line in lines where (110...904).contains(line.y) {
            if abs(line.x - 500) < 45 && line.compact.hasSuffix("加入了群聊") {
                result.joins += 1
                continue
            }
            // Light-theme text bubbles have a white inset on the left. Exclude
            // the gray background of names/timestamps and outgoing green bubbles.
            guard (152...260).contains(line.left), line.right < 885,
                  (1...4).allSatisfy({ pixel(line.left - $0 * 3, line.y) > 248 })
            else { continue }
            result.incomingTextLines += 1
            if mentions(line.text, alias: alias) { result.possibleMentions += 1 }
            result.lines?.append(line.text)
        }
        return result
    }

    func draft(matches expected: String) throws -> Bool {
        guard header("取消", x: 0...180), header("发表", x: 810...1000),
              header("发表文字", x: 390...610),
              lines.contains(where: { $0.compact == "谁可以看" && $0.y > 240 }),
              !lines.contains(where: { $0.compact == "不保留" }) else { throw CheckError.wrongPage }
        let body = lines.filter { (110...265).contains($0.y) && $0.left >= 50 }
        guard !body.isEmpty, !expected.isEmpty,
              !body[0].compact.hasPrefix("这一刻的想法") else { return false }
        return body.map(\.text).joined(separator: "\n") == expected
    }
}
