import Foundation
import Vision

// Coordinates use the same 0...1000 convention as the Android navigator.
struct Line {
    let text: String
    let left, right, y: Int
    var x: Int { (left + right) / 2 }
    var compact: String { text.filter { !$0.isWhitespace } }
}

struct Frame {
    let lines: [Line]
    let pixel: (Int, Int) -> UInt8

    init(lines: [Line], pixel: @escaping (Int, Int) -> UInt8) {
        self.lines = lines.sorted { $0.y < $1.y }
        self.pixel = pixel
    }

    init(png: Data) throws {
        guard let source = CGImageSourceCreateWithData(png as CFData, nil),
              CGImageSourceGetType(source) as String? == "public.png",
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = props[kCGImagePropertyPixelWidth] as? Int,
              let h = props[kCGImagePropertyPixelHeight] as? Int,
              (500...2400).contains(w), (w...5000).contains(h),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
              let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8,
                                  bytesPerRow: w, space: CGColorSpaceCreateDeviceGray(),
                                  bitmapInfo: CGImageAlphaInfo.none.rawValue),
              let bytes = ctx.data else { throw CheckError.invalidInput }
        ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
        let pixels = Data(bytes: bytes, count: w * h)
        let request = VNRecognizeTextRequest()
        request.recognitionLanguages = ["zh-Hans", "en-US"]
        request.usesLanguageCorrection = false
        try VNImageRequestHandler(cgImage: image).perform([request])
        let lines: [Line] = (request.results ?? []).compactMap { row in
            guard let text = row.topCandidates(1).first?.string else { return nil }
            let b = row.boundingBox
            return Line(text: text, left: Int(b.minX * 1000), right: Int(b.maxX * 1000),
                        y: Int((1 - b.midY) * 1000))
        }
        self.init(lines: lines) { x, y in
            pixels[min(999, max(0, y)) * h / 1000 * w + min(999, max(0, x)) * w / 1000]
        }
    }

    func header(_ text: String, x: ClosedRange<Int>) -> Bool {
        lines.contains { (45...102).contains($0.y) && x.contains($0.x) && $0.compact == text }
    }
}

enum CheckError: Error { case invalidInput, wrongPage }
