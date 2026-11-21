import AVFoundation
import Foundation
import ImageIO
import PhotosBackupCore

/// Writes a Live Photo's still and movie as one Google motion photo
/// (MotionPhoto). The still's pixels and metadata are copied, not
/// re-encoded; the movie's video and audio are copied into an MP4, the
/// container the format requires, without re-encoding either.
enum MotionPhotoWriter {
    struct Failure: LocalizedError {
        let errorDescription: String?
        init(_ message: String) { errorDescription = message }
    }

    /// Writes `output` from `still` and `movie`. Throws, writing nothing, when
    /// the still is neither JPEG nor HEIC, or the file would lose anything
    /// the still had (another image, an HDR gain map, depth, GPS): the
    /// caller then uploads the still alone, as before.
    static func write(still: URL, movie: URL, to output: URL) async throws {
        let scratch = output.deletingLastPathComponent().appendingPathComponent("motion-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: scratch, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: scratch) }

        let mp4 = scratch.appendingPathComponent("video.mp4")
        let presentation = try await remux(movie, to: mp4)
        let video = try Data(contentsOf: mp4)
        let taggedStill = scratch.appendingPathComponent("still")
        let kind = try stillKind(of: still)
        var padding = kind == .heic ? 8 : try MotionPhoto.jpegTrailingBytes(try Data(contentsOf: still))
        var tagged = try tag(still, as: kind, writingTo: taggedStill, padding: padding, videoLength: video.count, presentationMicros: presentation)
        if kind == .jpeg {
            // ImageIO may rewrite what follows the image (the gain map); the
            // XMP must give the length it actually wrote.
            let written = try MotionPhoto.jpegTrailingBytes(tagged)
            if written != padding {
                padding = written
                tagged = try tag(still, as: kind, writingTo: taggedStill, padding: padding, videoLength: video.count, presentationMicros: presentation)
                guard try MotionPhoto.jpegTrailingBytes(tagged) == padding else { throw Failure("the still's layout changed while tagging it") }
            }
        }
        let file = try MotionPhoto.assemble(still: tagged, kind: kind, video: video)
        try file.write(to: output, options: .atomic)
        do {
            try verify(output, against: still)
        } catch {
            try? FileManager.default.removeItem(at: output)
            throw error
        }
    }

    /// Copies the movie's first video track and first audio track into an
    /// MP4 as they are, and returns the time of the frame the still shows,
    /// in microseconds: Apple's still-image-time marker, else mid-movie.
    private static func remux(_ movie: URL, to mp4: URL) async throws -> Int64 {
        let asset = AVURLAsset(url: movie)
        let duration = try await asset.load(.duration)
        let composition = AVMutableComposition()
        var hasVideo = false
        for type in [AVMediaType.video, .audio] {
            guard let track = try await asset.loadTracks(withMediaType: type).first else { continue }
            let range = try await track.load(.timeRange)
            guard let copy = composition.addMutableTrack(withMediaType: type, preferredTrackID: kCMPersistentTrackID_Invalid) else {
                throw Failure("could not copy the Live Photo's \(type.rawValue) track")
            }
            try copy.insertTimeRange(range, of: track, at: range.start)
            if type == .video {
                copy.preferredTransform = try await track.load(.preferredTransform)
                hasVideo = true
            }
        }
        guard hasVideo else { throw Failure("the Live Photo's movie has no video track") }
        guard let session = AVAssetExportSession(asset: composition, presetName: AVAssetExportPresetPassthrough) else {
            throw Failure("could not prepare the Live Photo's video")
        }
        if #available(macOS 15, *) {
            try await session.export(to: mp4, as: .mp4)
        } else {
            session.outputURL = mp4
            session.outputFileType = .mp4
            await session.export()
            guard session.status == .completed else {
                throw Failure("could not copy the Live Photo's video: \(session.error?.localizedDescription ?? "unknown error")")
            }
        }
        let still = await stillImageTime(in: asset)
        let seconds = (still ?? CMTimeMultiplyByRatio(duration, multiplier: 1, divisor: 2)).seconds
        return seconds.isFinite ? Int64(seconds * 1_000_000) : 0
    }

    /// The video time of a Live Photo's still: a timed metadata item in its movie.
    private static func stillImageTime(in asset: AVAsset) async -> CMTime? {
        guard let tracks = try? await asset.loadTracks(withMediaType: .metadata) else { return nil }
        for track in tracks {
            guard let reader = try? AVAssetReader(asset: asset) else { return nil }
            let output = AVAssetReaderTrackOutput(track: track, outputSettings: nil)
            guard reader.canAdd(output) else { continue }
            reader.add(output)
            let groups = AVAssetReaderOutputMetadataAdaptor(assetReaderTrackOutput: output)
            guard reader.startReading() else { continue }
            defer { reader.cancelReading() }
            while let group = groups.nextTimedMetadataGroup() {
                if group.items.contains(where: { $0.identifier?.rawValue == "mdta/com.apple.quicktime.still-image-time" }) {
                    return group.timeRange.start
                }
            }
        }
        return nil
    }

    private static func stillKind(of still: URL) throws -> MotionPhoto.StillKind {
        guard let source = CGImageSourceCreateWithURL(still as CFURL, nil), let type = CGImageSourceGetType(source) else {
            throw Failure("could not read the Live Photo's still")
        }
        switch type as String {
        case "public.jpeg": return .jpeg
        case "public.heic", "public.heif": return .heic
        default: throw Failure("a Live Photo still of type \(type) cannot carry a motion photo")
        }
    }

    /// The still with the motion photo XMP merged into its own, copying the
    /// encoded image rather than decoding it; for a JPEG, with the NUL that
    /// ImageIO ends the packet with removed.
    private static func tag(_ still: URL, as kind: MotionPhoto.StillKind, writingTo output: URL, padding: Int,
                            videoLength: Int, presentationMicros: Int64) throws -> Data {
        guard let source = CGImageSourceCreateWithURL(still as CFURL, nil), let type = CGImageSourceGetType(source) else {
            throw Failure("could not read the Live Photo's still")
        }
        let packet = MotionPhoto.xmp(still: kind, padding: padding, videoLength: videoLength, presentationMicros: presentationMicros)
        guard let metadata = CGImageMetadataCreateFromXMPData(Data(packet.utf8) as CFData),
              let destination = CGImageDestinationCreateWithURL(output as CFURL, type, CGImageSourceGetCount(source), nil) else {
            throw Failure("could not prepare the motion photo metadata")
        }
        let options = [kCGImageDestinationMetadata: metadata, kCGImageDestinationMergeMetadata: true] as CFDictionary
        var error: Unmanaged<CFError>?
        guard CGImageDestinationCopyImageSource(destination, source, options, &error) else {
            throw Failure("could not add the motion photo metadata: \(error?.takeRetainedValue().localizedDescription ?? "unknown error")")
        }
        let data = try Data(contentsOf: output)
        return kind == .jpeg ? try MotionPhoto.withoutXMPTerminator(data) : data
    }

    /// The motion photo must show the same image as the still and keep what
    /// it carried: each image, its auxiliary data and its GPS.
    private static func verify(_ motion: URL, against still: URL) throws {
        guard let original = CGImageSourceCreateWithURL(still as CFURL, nil),
              let written = CGImageSourceCreateWithURL(motion as CFURL, nil) else {
            throw Failure("could not read the motion photo back")
        }
        let count = CGImageSourceGetCount(original)
        guard CGImageSourceGetCount(written) == count else { throw Failure("the motion photo lost an image") }
        var auxiliary: [CFString] = [kCGImageAuxiliaryDataTypeHDRGainMap, kCGImageAuxiliaryDataTypeDepth,
                                     kCGImageAuxiliaryDataTypeDisparity, kCGImageAuxiliaryDataTypePortraitEffectsMatte]
        if #available(macOS 15, *) { auxiliary.append(kCGImageAuxiliaryDataTypeISOGainMap) }
        for index in 0..<count {
            for type in auxiliary where CGImageSourceCopyAuxiliaryDataInfoAtIndex(original, index, type) != nil {
                guard CGImageSourceCopyAuxiliaryDataInfoAtIndex(written, index, type) != nil else {
                    throw Failure("the motion photo lost the still's \(type)")
                }
            }
            let before = CGImageSourceCopyPropertiesAtIndex(original, index, nil) as? [CFString: Any]
            let after = CGImageSourceCopyPropertiesAtIndex(written, index, nil) as? [CFString: Any]
            if before?[kCGImagePropertyGPSDictionary] != nil, after?[kCGImagePropertyGPSDictionary] == nil {
                throw Failure("the motion photo lost the still's location")
            }
            let taken = { (properties: [CFString: Any]?) in
                (properties?[kCGImagePropertyExifDictionary] as? [CFString: Any])?[kCGImagePropertyExifDateTimeOriginal] as? String
            }
            if taken(before) != taken(after) { throw Failure("the motion photo changed the still's capture date") }
            guard before?[kCGImagePropertyPixelWidth] as? Int == after?[kCGImagePropertyPixelWidth] as? Int,
                  before?[kCGImagePropertyPixelHeight] as? Int == after?[kCGImagePropertyPixelHeight] as? Int else {
                throw Failure("the motion photo's image differs from the still")
            }
        }
    }
}
