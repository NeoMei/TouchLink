import Foundation

func emit<T: Encodable>(_ value: T) throws {
    let enc = JSONEncoder()
    enc.outputFormatting = [.prettyPrinted, .sortedKeys]
    print(String(decoding: try enc.encode(value), as: UTF8.self))
}

func run() throws {
    var args = Array(CommandLine.arguments.dropFirst())
    let show = args.first == "--show-text"
    if show { args.removeFirst() }
    func load(_ path: String) throws -> Frame {
        let data = try path == "-" ? FileHandle.standardInput.readDataToEndOfFile()
            : Data(contentsOf: URL(fileURLWithPath: path), options: .mappedIfSafe)
        return try Frame(png: data)
    }
    switch args.first {
    case "group" where args.count == 4:
        try emit(load(args[3]).group(args[1], alias: args[2], showText: show))
    case "draft" where args.count == 3:
        try emit(["matches": load(args[2]).draft(matches: args[1])])
    case "moments" where args.count > 1:
        let pages = try args.dropFirst().map { path in
            try autoreleasepool { try load(path).timeline(showText: show) }
        }
        try emit(stitch(pages))
    default: throw CheckError.invalidInput
    }
}

do {
    try run()
} catch CheckError.wrongPage {
    FileHandle.standardError.write(Data("未确认目标页面，停止分析。\n".utf8))
    exit(2)
} catch {
    FileHandle.standardError.write(Data("用法：WeChatCheck [--show-text] group 群名 自己的昵称 PNG | moments PNG... | draft 预期文字 PNG\n".utf8))
    exit(1)
}
