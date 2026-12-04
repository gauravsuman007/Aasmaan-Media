import AppKit
let out = CommandLine.arguments[1]
let set = out.replacingOccurrences(of: ".icns", with: ".iconset")
try FileManager.default.createDirectory(atPath: set, withIntermediateDirectories: true)
for (n, s) in [("16x16", 16), ("16x16@2x", 32), ("32x32", 32), ("32x32@2x", 64), ("128x128", 128), ("128x128@2x", 256), ("256x256", 256), ("256x256@2x", 512), ("512x512", 512), ("512x512@2x", 1024)] {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: s, pixelsHigh: s, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let d = CGFloat(s)
    NSColor(red: 0.07, green: 0.067, blue: 0.075, alpha: 1).setFill()
    NSBezierPath(roundedRect: NSRect(x: d * 0.09, y: d * 0.09, width: d * 0.82, height: d * 0.82), xRadius: d * 0.19, yRadius: d * 0.19).fill()
    NSColor(red: 0.906, green: 0.541, blue: 0.325, alpha: 1).setFill()
    let p = NSBezierPath(); p.move(to: NSPoint(x: d * 0.38, y: d * 0.30)); p.line(to: NSPoint(x: d * 0.38, y: d * 0.70)); p.line(to: NSPoint(x: d * 0.72, y: d * 0.50)); p.close(); p.fill()
    try rep.representation(using: .png, properties: [:])!.write(to: URL(fileURLWithPath: "\(set)/icon_\(n).png"))
}
let t = Process(); t.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil"); t.arguments = ["-c", "icns", set, "-o", out]; try t.run(); t.waitUntilExit()
