import Foundation

struct Moment: Encodable {
    let imageRegions: Int
    let textLineCount: Int
    let text: [String]?
    let sample: [Int]
    // Never export image samples or author labels.
    enum CodingKeys: CodingKey { case imageRegions, textLineCount, text }

    func overlaps(_ other: Moment) -> Bool {
        guard !sample.isEmpty, imageRegions == other.imageRegions, sample.count == other.sample.count else { return false }
        return zip(sample, other.sample).reduce(0) { $0 + abs($1.0 - $1.1) } < 6 * sample.count
    }
}

// Keep the most complete copy of the overlap between successive viewports.
// Identical posts within a single frame remain distinct.
func stitch(_ pages: [[Moment]]) -> [Moment] {
    var result: [Moment] = []
    for page in pages {
        let overlap = stride(from: min(page.count, result.count), through: 1, by: -1).first { count in
            zip(result.suffix(count), page.prefix(count)).allSatisfy { $0.overlaps($1) }
        } ?? 0
        result.append(contentsOf: page.dropFirst(overlap))
    }
    return result
}

private func runs(_ range: Range<Int>, gap: Int, minimum: Int, matches: (Int) -> Bool) -> [Range<Int>] {
    var result: [Range<Int>] = []
    for i in range where matches(i) {
        if let last = result.last, i - last.upperBound <= gap {
            result[result.count - 1] = last.lowerBound..<(i + 1)
        } else {
            result.append(i..<(i + 1))
        }
    }
    return result.filter { $0.count >= minimum }
}

extension Frame {
    // Light theme. Anchor each card to a relative timestamp. Dense rectangles
    // above that row are visual candidates, including video cover images.
    func timeline(showText: Bool = false) throws -> [Moment] {
        let times = lines.filter {
            (145...215).contains($0.left) && $0.y > 126 &&
                $0.compact.wholeMatch(of: #/(刚刚|[0-9]+(分钟|小时|天)前|昨天)/#) != nil
        }
        guard !times.isEmpty,
              header("朋友圈", x: 400...600) || (times.count >= 2 && times[0].y > 460),
              !lines.contains(where: { $0.y > 915 && $0.compact == "通讯录" })
        else { throw CheckError.wrongPage }
        var start = header("朋友圈", x: 400...600) ? 106 : 445
        var cards: [Moment] = []
        for time in times {
            let bottom = time.y - 10
            guard start < bottom else { continue }
            let rows = runs(start..<bottom, gap: 3, minimum: 60) { y in
                stride(from: 190, to: 420, by: 6).filter { pixel($0, y) < 232 }.count >= 23
            }
            var sample: [Int] = []
            var count = 0
            for row in rows {
                let cols = runs(163..<943, gap: 2, minimum: 115) { x in
                    stride(from: row.lowerBound, to: row.upperBound, by: 3)
                        .filter { pixel(x, $0) < 232 }.count * 6 > row.count
                }
                for col in cols {
                    count += 1
                    for i in 0..<6 {
                        for j in 0..<6 {
                            let x = col.lowerBound + col.count * (2 * j + 1) / 12
                            let y = row.lowerBound + row.count * (2 * i + 1) / 12
                            var total = 0
                            for dx in -3...3 {
                                for dy in -2...2 { total += Int(pixel(x + dx, y + dy)) }
                            }
                            sample.append(total / 35)
                        }
                    }
                }
            }
            let bodyEnd = rows.first?.lowerBound ?? bottom
            var body = lines.filter { (start..<bodyEnd).contains($0.y) && (153...218).contains($0.left) }
            // A name aligns with the top of the avatar. Skip it on complete cards.
            if let first = body.first, (60...131).filter({ pixel($0, first.y) < 242 }).count > 30 {
                body.removeFirst()
            }
            cards.append(Moment(imageRegions: count, textLineCount: body.count,
                                text: showText ? body.map(\.text) : nil, sample: sample))
            start = time.y + 15
        }
        return cards
    }
}
