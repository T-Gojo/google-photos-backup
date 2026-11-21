import Foundation

/// Google's Motion Photo format 1.0 (developer.android.com/media/platform/motion-photo-format):
/// one file holding a still and a short video, which Google Photos plays as
/// a motion photo. A Live Photo is a still and a separate movie, and Google
/// Photos never joins two uploads into one item, so the app writes the pair
/// into this format and uploads that single file.
///
/// The still keeps its own encoding: only an XMP packet is added to it. The
/// video follows the still, after an 8-byte `mpvd` box header for HEIC
/// (the format's rule for ISOBMFF images) or directly after the JPEG.
public enum MotionPhoto {
    public enum StillKind: Equatable, Sendable {
        case jpeg, heic

        var mime: String { self == .jpeg ? "image/jpeg" : "image/heic" }
    }

    /// The Camera and Container XMP that marks the file as a motion photo
    /// and says where its video is: the last `videoLength` bytes.
    /// `presentationMicros` is the video time of the frame the still shows.
    /// `padding` is what lies between the end of the primary image and the
    /// video: for HEIC the `mpvd` box header (8), for JPEG whatever follows
    /// the primary image's end (an iPhone's HDR gain map; see jpegTrailingBytes).
    public static func xmp(still: StillKind, padding: Int, videoLength: Int, presentationMicros: Int64) -> String {
        """
        <x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">\
        <rdf:Description rdf:about="" xmlns:Camera="http://ns.google.com/photos/1.0/camera/" \
        xmlns:Container="http://ns.google.com/photos/1.0/container/" \
        xmlns:Item="http://ns.google.com/photos/1.0/container/item/" \
        Camera:MotionPhoto="1" Camera:MotionPhotoVersion="1" \
        Camera:MotionPhotoPresentationTimestampUs="\(max(0, presentationMicros))">\
        <Container:Directory><rdf:Seq>\
        <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="\(still.mime)" Item:Semantic="Primary" \
        Item:Length="0" Item:Padding="\(padding)"/></rdf:li>\
        <rdf:li rdf:parseType="Resource"><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" \
        Item:Length="\(videoLength)"/></rdf:li>\
        </rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>
        """
    }

    /// The upload name: the format asks for a stem ending in "MP", as the
    /// Pixel camera names them (PXL_….MP.jpg). IMG_1234.HEIC -> IMG_1234.MP.HEIC.
    public static func filename(for name: String) -> String {
        let ext = (name as NSString).pathExtension
        let stem = (name as NSString).deletingPathExtension
        if stem.hasSuffix("MP") { return name }
        return ext.isEmpty ? "\(stem).MP" : "\(stem).MP.\(ext)"
    }

    /// The finished file: the still with its XMP, then the video. A JPEG
    /// still is taken as tagged (see withoutXMPTerminator).
    public static func assemble(still: Data, kind: StillKind, video: Data) throws -> Data {
        var file = still
        if kind == .heic {
            let size = video.count + 8
            // A 32-bit box size; a size of 0 ("to the end") is not allowed.
            guard size <= Int(UInt32.max) else { throw FormatError("the Live Photo's video is too large") }
            withUnsafeBytes(of: UInt32(size).bigEndian) { file.append(contentsOf: $0) }
            file.append(contentsOf: Array("mpvd".utf8))
        }
        file.append(video)
        return file
    }

    /// ImageIO ends a JPEG's XMP packet with a NUL byte inside its APP1
    /// segment; XMP readers stop there (Google's motion_photo_checker reports
    /// NoActiveRule), so the NULs go and the segment length shrinks to match.
    public static func withoutXMPTerminator(_ jpeg: Data) throws -> Data {
        let bytes = [UInt8](jpeg)
        let signature = Array("http://ns.adobe.com/xap/1.0/\u{0}".utf8)
        var found: Data?
        _ = try walkSegments(bytes) { marker, index, length in
            let body = index + 4
            guard marker == 0xE1, length - 2 >= signature.count, Array(bytes[body..<body + signature.count]) == signature else { return true }
            var end = index + 2 + length
            var trimmed = 0
            while end > body + signature.count, bytes[end - 1] == 0 { end -= 1; trimmed += 1 }
            if trimmed == 0 { found = jpeg; return false }
            var result = Array(bytes[..<index])
            let newLength = length - trimmed
            result += [0xFF, 0xE1, UInt8(newLength >> 8), UInt8(newLength & 0xFF)]
            result += bytes[body..<end]
            result += bytes[(index + 2 + length)...]
            found = Data(result)
            return false
        }
        guard let found else { throw FormatError("the still has no XMP packet") }
        return found
    }

    /// The bytes after the JPEG's primary image: an iPhone keeps its HDR gain
    /// map and other auxiliary images there, as further JPEGs (MPF). They
    /// become the primary item's Padding, so the video still starts where the
    /// XMP says. Like Google's reference reader (libmotionphoto's
    /// MotionPhotoJpegInfoBuilder, image limit 2), a JPEG that starts right
    /// after the first, the gain map, counts as part of the primary image.
    public static func jpegTrailingBytes(_ jpeg: Data) throws -> Int {
        let bytes = [UInt8](jpeg)
        var end = try imageEnd(bytes, from: 0)
        var next = end
        while next < bytes.count, bytes[next] == 0 { next += 1 }
        if next + 1 < bytes.count, bytes[next] == 0xFF, bytes[next + 1] == 0xD8 {
            end = try imageEnd(bytes, from: next)
        }
        return bytes.count - end
    }

    /// Where the JPEG starting at `start` ends, just past its EOI marker.
    private static func imageEnd(_ bytes: [UInt8], from start: Int) throws -> Int {
        guard let scan = try walkSegments(bytes, from: start, { _, _, _ in true }) else {
            throw FormatError("the JPEG has no image data")
        }
        // Entropy-coded data never holds FF D9 (an FF is always followed by
        // 00 or a restart marker), so the first one after the scan ends it.
        var index = scan
        while index + 1 < bytes.count {
            if bytes[index] == 0xFF, bytes[index + 1] == 0xD9 { return index + 2 }
            index += 1
        }
        throw FormatError("the JPEG's image data has no end")
    }

    /// Calls `visit(marker, offset, length)` for each segment before the
    /// image data until it returns false; returns the start-of-scan offset.
    @discardableResult
    private static func walkSegments(_ bytes: [UInt8], from start: Int = 0, _ visit: (UInt8, Int, Int) throws -> Bool) throws -> Int? {
        guard bytes.count > start + 4, bytes[start] == 0xFF, bytes[start + 1] == 0xD8 else { throw FormatError("not a JPEG") }
        var index = start + 2
        while index + 4 <= bytes.count, bytes[index] == 0xFF {
            let marker = bytes[index + 1]
            if marker == 0xFF { index += 1; continue }  // fill byte
            if marker == 0xD9 { return nil }
            let length = Int(bytes[index + 2]) << 8 | Int(bytes[index + 3])
            guard length >= 2, index + 2 + length <= bytes.count else { throw FormatError("a JPEG segment runs past the file") }
            if marker == 0xDA { return index }
            if try !visit(marker, index, length) { return nil }
            index += 2 + length
        }
        throw FormatError("the JPEG's segments are malformed")
    }

    public struct FormatError: LocalizedError, Equatable {
        public let errorDescription: String?
        init(_ message: String) { errorDescription = message }
    }
}
