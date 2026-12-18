import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

/// Owns every on-disk path and resume-data mutation used by downloads.
enum DownloadFileStore {
    private static let cachedDownloadsRoot: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let directory = base.appendingPathComponent("Downloads", isDirectory: true)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }()

    static func downloadsRoot() -> URL {
        cachedDownloadsRoot
    }

    /// On-disk base name for one download. Namespaced by site (the store
    /// is per-site, but files share one root: the same code+quality on
    /// two sites must not overwrite each other) and sanitized (some
    /// codes contain query-like text, quality labels contain
    /// spaces/Chinese; neither is a safe file name as-is).
    static func baseName(videoCode: String, quality: String) -> String {
        "\(AppDomain.currentSite.rawValue)_\(sanitized(videoCode))_\(sanitized(quality))"
    }

    private static func sanitized(_ value: String) -> String {
        let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_"))
        let cleaned = value.unicodeScalars
            .map { allowed.contains($0) ? Character($0) : "_" }
        let collapsed = String(cleaned)
            .split(separator: "_", omittingEmptySubsequences: true)
            .joined(separator: "_")
        return collapsed.isEmpty ? "video" : String(collapsed.prefix(120))
    }

    /// Pre-namespacing file name, kept only so downloads finished by
    /// older builds stay playable/deletable.
    private static func legacyBaseName(videoCode: String, quality: String) -> String {
        "\(videoCode)_\(quality)"
    }

    static func videoURL(videoCode: String, quality: String) -> URL {
        downloadsRoot().appendingPathComponent("\(baseName(videoCode: videoCode, quality: quality)).mp4")
    }

    static func tsURL(videoCode: String, quality: String) -> URL {
        downloadsRoot().appendingPathComponent("\(baseName(videoCode: videoCode, quality: quality)).ts")
    }

    /// Assembled HLS downloads land as `.ts` (or fragmented `.mp4`);
    /// direct downloads are `.mp4`. Resolve whichever file exists,
    /// including the legacy un-namespaced name.
    static func existingVideoURL(videoCode: String, quality: String) -> URL {
        let candidates = [
            videoURL(videoCode: videoCode, quality: quality),
            tsURL(videoCode: videoCode, quality: quality),
            downloadsRoot().appendingPathComponent("\(legacyBaseName(videoCode: videoCode, quality: quality)).mp4"),
            downloadsRoot().appendingPathComponent("\(legacyBaseName(videoCode: videoCode, quality: quality)).ts"),
        ]
        return candidates.first { FileManager.default.fileExists(atPath: $0.path) } ?? candidates[0]
    }

    /// Called synchronously while URLSession still owns the temporary file.
    static func installVideo(from source: URL, response: URLResponse?, to destination: URL) throws {
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw URLError(.cannotParseResponse)
        }
        // CDNs may serve a challenge or an error document with HTTP 200.
        // Some valid videos arrive as octet-stream or without a media type.
        let mime = http.mimeType?.lowercased() ?? ""
        // An HLS playlist is text, not a video: it must go through the
        // segment assembler, never be installed as a finished download.
        guard !mime.hasPrefix("text/"), mime != "application/json", !mime.hasSuffix("+json"),
              mime != "application/xml", !mime.hasSuffix("+xml"),
              !mime.contains("mpegurl") else {
            throw URLError(.cannotDecodeContentData)
        }
        let attributes = try FileManager.default.attributesOfItem(atPath: source.path)
        let size = (attributes[.size] as? NSNumber)?.int64Value ?? 0
        guard size > 0 else { throw URLError(.zeroByteResource) }
        // A few KB cannot be a watchable video; that is a playlist or an
        // error document that slipped past the MIME check.
        guard size >= 100_000 else { throw URLError(.cannotDecodeContentData) }

        // Stage on the destination volume. POSIX rename atomically installs
        // the completed copy, including when a previous download exists.
        let staged = destination.deletingLastPathComponent().appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: staged) }
        try FileManager.default.copyItem(at: source, to: staged)
        guard rename(staged.path, destination.path) == 0 else {
            throw NSError(domain: NSPOSIXErrorDomain, code: Int(errno))
        }
    }

    static func resumeDataURL(videoCode: String, quality: String) -> URL {
        downloadsRoot().appendingPathComponent("\(baseName(videoCode: videoCode, quality: quality)).resume")
    }

    static func coverURL(videoCode: String, quality: String) -> URL {
        // Prefer an existing legacy cover so old downloads keep theirs.
        let current = downloadsRoot()
            .appendingPathComponent("\(baseName(videoCode: videoCode, quality: quality)).cover")
        if FileManager.default.fileExists(atPath: current.path) { return current }
        let legacy = downloadsRoot()
            .appendingPathComponent("\(legacyBaseName(videoCode: videoCode, quality: quality)).cover")
        return FileManager.default.fileExists(atPath: legacy.path) ? legacy : current
    }

    static func consumeResumeData(videoCode: String, quality: String) -> Data? {
        let url = resumeDataURL(videoCode: videoCode, quality: quality)
        guard let data = try? Data(contentsOf: url) else { return nil }
        try? FileManager.default.removeItem(at: url)
        return data
    }

    static func saveResumeData(_ data: Data, videoCode: String, quality: String) {
        try? data.write(to: resumeDataURL(videoCode: videoCode, quality: quality), options: .atomic)
    }

    static func removeFiles(videoCode: String, quality: String) {
        let legacy = legacyBaseName(videoCode: videoCode, quality: quality)
        let urls = [
            videoURL(videoCode: videoCode, quality: quality),
            tsURL(videoCode: videoCode, quality: quality),
            resumeDataURL(videoCode: videoCode, quality: quality),
            coverURL(videoCode: videoCode, quality: quality),
            downloadsRoot().appendingPathComponent("\(legacy).mp4"),
            downloadsRoot().appendingPathComponent("\(legacy).ts"),
            downloadsRoot().appendingPathComponent("\(legacy).resume"),
            downloadsRoot().appendingPathComponent("\(legacy).cover"),
        ]
        urls.forEach { try? FileManager.default.removeItem(at: $0) }
    }
}
