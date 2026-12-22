import CoreGraphics
import ScrollCore

enum EditorPixels {
    private static let bitmapInfo = CGBitmapInfo.byteOrder32Little.rawValue |
        CGImageAlphaInfo.premultipliedFirst.rawValue

    static func render(_ image: CGImage, plan: CropPlan) -> CGImage? {
        let height = Int(plan.keptHeight)
        guard height > 0 else { return nil }
        if height == image.height { return image }

        let rows = plan.keptRows
        if let only = rows.first, rows.count == 1 {
            return image.cropping(to: CGRect(x: 0, y: Int(only.top), width: image.width, height: height))
        }

        let space = image.colorSpace.flatMap { $0.model == .rgb ? $0 : nil }
        guard let context = CGContext(data: nil, width: image.width, height: height,
                                      bitsPerComponent: 8, bytesPerRow: 0,
                                      space: space ?? CGColorSpaceCreateDeviceRGB(),
                                      bitmapInfo: bitmapInfo) else { return nil }
        context.interpolationQuality = .none
        context.setBlendMode(.copy)
        // Source rows count down from the top. Quartz destinations count up from the bottom.
        var y = height
        for part in rows {
            let count = Int(part.height)
            let rect = CGRect(x: 0, y: Int(part.top), width: image.width, height: count)
            guard let strip = image.cropping(to: rect) else { return nil }
            y -= count
            context.draw(strip, in: CGRect(x: 0, y: y, width: image.width, height: count))
        }
        return context.makeImage()
    }

    static func scan(_ image: CGImage) -> SnapRows? {
        guard image.height <= 1_000_000 else { return nil }
        // SnapRows probes at most 128 column centers. Sample those centers before
        // crossing the framework boundary, keeping every native vertical row.
        let width = min(128, image.width)
        let batch = min(256, image.height)
        guard let context = CGContext(data: nil, width: width, height: batch,
                                      bitsPerComponent: 8, bytesPerRow: width * 4,
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: bitmapInfo),
              let data = context.data else { return nil }
        context.interpolationQuality = .none
        context.setBlendMode(.copy)
        let pixels = data.assumingMemoryBound(to: Int32.self)
        let buffer = KotlinIntArray(size: Int32(width * batch))
        let scan = SnapRows.Scan(width: Int32(width), height: Int32(image.height))
        for y in stride(from: 0, to: image.height, by: batch) {
            guard !Task.isCancelled else { return nil }
            let count = min(batch, image.height - y)
            let rect = CGRect(x: 0, y: y, width: image.width, height: count)
            guard let strip = image.cropping(to: rect) else { return nil }
            context.draw(strip, in: CGRect(x: 0, y: 0, width: width, height: count))
            let offset = (batch - count) * width
            for index in 0..<(count * width) {
                buffer.set(index: Int32(index), value: pixels[offset + index])
            }
            scan.consume(pixels: buffer, count: Int32(count))
        }
        return scan.finish()
    }
}
