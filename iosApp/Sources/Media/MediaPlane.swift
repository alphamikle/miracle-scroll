import CoreGraphics
import Foundation
import ScrollCore

// Display axes in the coded raster. Translation is removed by aligning the
// transformed bounding box with the origin, including for mirrored captures.
struct MediaAxes {
    let a, b, c, d: Int

    init(exif: Int) throws {
        switch exif {
        case 1: (a, b, c, d) = (1, 0, 0, 1)
        case 2: (a, b, c, d) = (-1, 0, 0, 1)
        case 3: (a, b, c, d) = (-1, 0, 0, -1)
        case 4: (a, b, c, d) = (1, 0, 0, -1)
        case 5: (a, b, c, d) = (0, 1, 1, 0)
        case 6: (a, b, c, d) = (0, 1, -1, 0)
        case 7: (a, b, c, d) = (0, -1, -1, 0)
        case 8: (a, b, c, d) = (0, -1, 1, 0)
        default: throw ImportIssue.unreadableImage
        }
    }

    init(transform: CGAffineTransform) throws {
        func axis(_ value: CGFloat) throws -> Int {
            guard abs(value) < 1.001, abs(value - value.rounded()) < 0.001 else {
                throw ImportIssue.unreadableVideo
            }
            return Int(value.rounded())
        }
        a = try axis(transform.a)
        b = try axis(transform.b)
        c = try axis(transform.c)
        d = try axis(transform.d)
        guard abs(a) + abs(b) == 1, abs(c) + abs(d) == 1, abs(a * d - b * c) == 1 else {
            throw ImportIssue.unreadableVideo
        }
    }

    func size(width: Int, height: Int) -> CGSize {
        a == 0 ? CGSize(width: height, height: width) : CGSize(width: width, height: height)
    }
}

// Borrowed only while the bitmap is alive or the decoder buffer is locked.
// Row and column steps are signed byte offsets, independent of row padding.
struct MediaPlane {
    let width, height: Int
    private let origin: UnsafeRawPointer
    private let stepX, stepY: Int
    private let luma: Bool

    init(_ data: UnsafeRawPointer, width: Int, height: Int, stride: Int, axes: MediaAxes, luma: Bool) {
        let size = axes.size(width: width, height: height)
        self.width = Int(size.width)
        self.height = Int(size.height)
        self.luma = luma
        let bytes = luma ? 1 : 4
        let left = axes.a + axes.b < 0 ? width - 1 : 0
        let top = axes.c + axes.d < 0 ? height - 1 : 0
        origin = data + top * stride + left * bytes
        stepX = axes.a * bytes + axes.c * stride
        stepY = axes.b * bytes + axes.d * stride
    }

    func sample(time: Int64) throws -> RecordingSample {
        let columns = Int(ImportPlanner.shared.columns)
        let offsets = (0..<columns).map { ((2 * $0 + 1) * width / (2 * columns)) * stepX }
        var bytes = Data(count: height * columns)
        try bytes.withUnsafeMutableBytes { (values: UnsafeMutableRawBufferPointer) in
            var index = 0
            for y in 0..<height {
                if y % 64 == 0 { try Task.checkCancellation() }
                let row = (origin + y * stepY).assumingMemoryBound(to: UInt8.self)
                for offset in offsets {
                    let value: UInt8
                    if luma {
                        value = row[offset]
                    } else {
                        let blue = Int(row[offset]), green = Int(row[offset + 1]), red = Int(row[offset + 2])
                        value = UInt8((77 * red + 150 * green + 29 * blue) >> 8)
                    }
                    values[index] = value
                    index += 1
                }
            }
        }
        let values = SampleBytes.shared.doCopy(data: bytes)
        return try RecordingSample(timeUs: time, width: Int32(width), height: Int32(height), luma: values)
    }

    func copy(x: Int, y: Int, count: Int, rows: Int, into destination: UnsafeMutableRawPointer,
              stride: Int) throws {
        guard !luma, x >= 0, y >= 0, count > 0, rows >= 0, x + count <= width, y + rows <= height else {
            throw ImportIssue.motion
        }
        for line in 0..<rows {
            if line % 64 == 0 { try Task.checkCancellation() }
            let source = origin + (y + line) * stepY + x * stepX
            let target = destination + line * stride
            if stepX == 4 {
                target.copyMemory(from: source, byteCount: count * 4)
            } else {
                let pixels = target.assumingMemoryBound(to: UInt32.self)
                for column in 0..<count {
                    pixels[column] = source.load(fromByteOffset: column * stepX, as: UInt32.self)
                }
            }
        }
    }
}
