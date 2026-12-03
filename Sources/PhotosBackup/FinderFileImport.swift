import CryptoKit
import Foundation
import UniformTypeIdentifiers

/// Finder selections use content identities, so choosing the same bytes again
/// can reuse the saved Google confirmation even if the path or name changed.
enum FinderFileImport {
    static let prefix = "finder-file:"

    struct Prepared: Sendable {
        var files: [String: URL] = [:]
        var skipped = 0
        var duplicates = 0
        var failed = 0
    }

    static func prepare(_ urls: [URL]) -> Prepared {
        var result = Prepared()
        for url in urls {
            guard url.isFileURL else { result.skipped += 1; continue }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            var copied: URL?
            do {
                let values = try url.resourceValues(forKeys: [.isRegularFileKey, .contentTypeKey])
                guard values.isRegularFile == true, let type = values.contentType,
                      type.conforms(to: .image) || type.conforms(to: .movie) || type.conforms(to: .video) else {
                    result.skipped += 1
                    continue
                }
                let file = try PickedFile(copying: url)
                copied = file.url
                let handle = try FileHandle(forReadingFrom: file.url)
                defer { try? handle.close() }
                var hash = SHA256()
                while let data = try handle.read(upToCount: 1024 * 1024), !data.isEmpty { hash.update(data: data) }
                let id = prefix + hash.finalize().map { String(format: "%02x", $0) }.joined()
                if result.files[id] == nil { result.files[id] = file.url }
                else { result.duplicates += 1; PickedFile.discard(file.url) }
            } catch {
                if let copied { PickedFile.discard(copied) }
                result.failed += 1
            }
        }
        return result
    }
}
