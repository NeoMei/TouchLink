import Foundation

// Standalone so the tests also run on Macs with just Command Line Tools.
private var checks = 0
func check(_ condition: Bool, line: Int = #line) {
    precondition(condition, "Failed at line \(line)")
    checks += 1
}

func row(_ text: String, _ x: Int, _ y: Int) -> Line {
    Line(text: text, left: x, right: x + 80, y: y)
}

let group = [
    row("示例群（3）", 460, 80),
    row("你邀请小林加入了群聊", 460, 205),
    row("小林", 194, 263),
    row("你好", 188, 300),
    row("@小明 在吗", 188, 410),
    row("@小明助手 你好", 188, 480),
    row("自己发的消息", 574, 570),
]
let chat = Frame(lines: group) { _, y in [300, 410, 480].contains(y) ? 255 : 237 }
let report = try chat.group("示例群", alias: "小明")
check(report.memberCount == 3 && report.joins == 1)
check(report.incomingTextLines == 3 && report.possibleMentions == 1)
check(report.lines == nil)
check((try? chat.group("示例", alias: "小明")) == nil)
check((try? chat.group("示例群", alias: "小明", showText: true).lines?.first) == "你好")
for bad in ["@小明助手", "有人@我", "转发邮箱a@小明", "@小明2", "他@小明 在吗"] {
    check(!mentions(bad, alias: "小明"))
}
check(mentions("早上好 ＠小明，", alias: "小明"))
check(mentions("@小.明?", alias: "小.明"))
check(!mentions("@小明?", alias: "小.明"))
check(!mentions("@我", alias: ""))
let duplicate = Frame(lines: group + [group[0]], pixel: chat.pixel)
check((try? duplicate.group("示例群", alias: "小明")) == nil)
let privateChat = Frame(lines: [row("示例群", 460, 80)], pixel: chat.pixel)
check((try? privateChat.group("示例群", alias: "小明")) == nil)
let draft = [row("发表文字", 460, 80), row("发表", 865, 80),
             row("取消", 40, 80), row("你好", 85, 148), row("谁可以看", 182, 485)]
let editor = Frame(lines: draft, pixel: chat.pixel)
check(try editor.draft(matches: "你好"))
check(try !editor.draft(matches: "你好啊"))
let dialog = Frame(lines: draft + [row("不保留", 266, 570)], pixel: chat.pixel)
check((try? dialog.draft(matches: "你好")) == nil)
check((try? chat.timeline()) == nil)
let lines = [row("朋友圈", 460, 80), row("动态内容", 181, 156), row("2分钟前", 180, 400)]
func card(color: UInt8, offset: Int) throws -> [Moment] {
    let frame = Frame(lines: lines) { x, y in
        if (200..<320).contains(y - offset) && ((180..<420).contains(x) || (432..<672).contains(x)) {
            return color
        }
        return 255
    }
    return try frame.timeline()
}
let a = try card(color: 90, offset: 0)
let b = try card(color: 90, offset: 14)
let c = try card(color: 170, offset: 0)
check(a.count == 1 && a[0].imageRegions == 2 && a[0].textLineCount == 1)
check(a[0].text == nil)
check(stitch([a, b, c]).count == 2)
check(stitch([a + a]).count == 2)
let encoded = String(decoding: try JSONEncoder().encode(a), as: UTF8.self)
check(!encoded.contains("sample") && !encoded.contains("动态内容"))
let noImage = try Frame(lines: lines, pixel: { _, _ in 255 }).timeline()
check(stitch([noImage, noImage]).count == 2)
check(stitch([]).isEmpty)
check((try? Frame(png: Data([1,2,3]))) == nil)
print("\(checks) checks passed")
