import Foundation
@testable import PhotosBackup
import XCTest

final class FinderFileImportTests: XCTestCase {
    func testSelectionCopiesMediaDeduplicatesBytesAndLeavesOriginalsUntouched() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let original = root.appendingPathComponent("photo.jpg")
        let duplicate = root.appendingPathComponent("same-photo.jpg")
        let movie = root.appendingPathComponent("clip.mov")
        let document = root.appendingPathComponent("notes.txt")
        try Data([1, 2, 3]).write(to: original)
        try Data([1, 2, 3]).write(to: duplicate)
        try Data([4, 5, 6]).write(to: movie)
        try Data([7]).write(to: document)
        let result = FinderFileImport.prepare([original, duplicate, movie, document, root, URL(string: "https://example.test/photo.jpg")!])
        defer { result.files.values.forEach(PickedFile.discard) }
        XCTAssertEqual(result.files.count, 2)
        XCTAssertEqual(result.skipped, 3)
        XCTAssertEqual(result.duplicates, 1)
        XCTAssertEqual(result.failed, 0)
        XCTAssertEqual(Set(result.files.values.map(\.lastPathComponent)), ["photo.jpg", "clip.mov"])
        XCTAssertEqual(try Data(contentsOf: original), Data([1, 2, 3]))
        XCTAssertTrue(result.files.values.allSatisfy { $0.deletingLastPathComponent() != root })
        let again = FinderFileImport.prepare([original])
        defer { again.files.values.forEach(PickedFile.discard) }
        XCTAssertTrue(Set(again.files.keys).isSubset(of: Set(result.files.keys)))
        try Data([9, 8, 7]).write(to: original)
        let changed = FinderFileImport.prepare([original])
        defer { changed.files.values.forEach(PickedFile.discard) }
        XCTAssertTrue(Set(changed.files.keys).isDisjoint(with: Set(result.files.keys)))
    }
}
