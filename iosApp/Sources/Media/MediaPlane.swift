import Accelerate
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

    // Reuse only the sampling grid and scratch bytes. The tracker retains its
    // own copy, and decoder padding can change even at a fixed resolution.
    struct Sampler {
        private let columns = Int(ImportPlanner.shared.columns)
        private var width = 0, stepX = 0
        private var offsets = [Int]()
        private var bytes = Data()

        mutating func sample(_ plane: MediaPlane, time: Int64) throws -> RecordingSample {
            if width != plane.width || stepX != plane.stepX {
                width = plane.width
                stepX = plane.stepX
                offsets = (0..<columns).map { ((2 * $0 + 1) * width / (2 * columns)) * stepX }
            }
            let count = plane.height * columns
            if bytes.count != count { bytes = Data(count: count) }
            let grid = offsets
            try bytes.withUnsafeMutableBytes { (buffer: UnsafeMutableRawBufferPointer) in
                guard let base = buffer.baseAddress else { throw ImportIssue.motion }
                try plane.gather(grid, into: base.assumingMemoryBound(to: UInt8.self))
            }
            let values = SampleBytes.shared.doCopy(data: bytes)
            return try RecordingSample(timeUs: time, width: Int32(width), height: Int32(plane.height), luma: values)
        }
    }

    func sample(time: Int64) throws -> RecordingSample {
        var sampler = Sampler()
        return try sampler.sample(self, time: time)
    }

    private func gather(_ offsets: [Int], into values: UnsafeMutablePointer<UInt8>) throws {
        let columns = offsets.count
        for start in stride(from: 0, to: height, by: 64) {
            try Task.checkCancellation()
            let rows = min(64, height - start)
            let source = (origin + start * stepY).assumingMemoryBound(to: UInt8.self)
            let target = values + start * columns
            if luma && abs(stepY) == 1 {
                // A quarter turn makes consecutive display rows adjacent in memory.
                for x in offsets.indices {
                    let line = source + offsets[x]
                    for y in 0..<rows { target[y * columns + x] = line[y * stepY] }
                }
            } else if luma {
                for y in 0..<rows {
                    let row = source + y * stepY
                    let out = target + y * columns
                    for x in offsets.indices { out[x] = row[offsets[x]] }
                }
            } else {
                for y in 0..<rows {
                    let row = source + y * stepY
                    let out = target + y * columns
                    for x in offsets.indices {
                        let offset = offsets[x]
                        let blue = Int(row[offset]), green = Int(row[offset + 1]), red = Int(row[offset + 2])
                        out[x] = UInt8((77 * red + 150 * green + 29 * blue) >> 8)
                    }
                }
            }
        }
    }

    func copy(x: Int, y: Int, count: Int, rows: Int, into destination: UnsafeMutableRawPointer,
              stride: Int) throws {
        guard !luma, x >= 0, y >= 0, count > 0, rows >= 0, x + count <= width, y + rows <= height else {
            throw ImportIssue.motion
        }
        for start in Swift.stride(from: 0, to: rows, by: 64) {
            try Task.checkCancellation()
            let lines = min(64, rows - start)
            let source = origin + (y + start) * stepY + x * stepX
            let target = destination + start * stride
            if stepX == 4 && stepY == count * 4 && stride == stepY {
                target.copyMemory(from: source, byteCount: lines * stride)
            } else if stepX == 4 {
                for line in 0..<lines {
                    (target + line * stride).copyMemory(from: source + line * stepY, byteCount: count * 4)
                }
            } else if (stepY == 4 && stepX < -4) || (stepY == -4 && stepX > 4) {
                // Rotate only the selected rectangle. Its coded dimensions are
                // exactly swapped, so vImage moves whole pixels without sampling.
                let clockwise = stepY == 4
                let first = source + (clockwise ? (count - 1) * stepX : (lines - 1) * stepY)
                var input = vImage_Buffer(data: UnsafeMutableRawPointer(mutating: first),
                                          height: UInt(count), width: UInt(lines), rowBytes: abs(stepX))
                var output = vImage_Buffer(data: target, height: UInt(lines), width: UInt(count), rowBytes: stride)
                let turn = clockwise ? kRotate90DegreesClockwise : kRotate90DegreesCounterClockwise
                if vImageRotate90_ARGB8888(&input, &output, UInt8(turn), [0, 0, 0, 0],
                                           vImage_Flags(kvImageDoNotTile)) == kvImageNoError { continue }
                // Overwrite any partially rotated output using the scalar path.
            }
            if stepX != 4 {
                for line in 0..<lines {
                    let row = source + line * stepY
                    let pixels = (target + line * stride).assumingMemoryBound(to: UInt32.self)
                    for column in 0..<count {
                        pixels[column] = row.loadUnaligned(fromByteOffset: column * stepX, as: UInt32.self)
                    }
                }
            }
        }
    }
}
