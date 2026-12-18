import CommonCrypto
import Foundation

/// Downloads an HLS stream by fetching its media playlist and assembling
/// the segments into one local file. The original downloader assumed every
/// source was a direct MP4 (true for Hanime1); the other sites serve HLS,
/// where downloading the playlist URL alone yields a few KB of text that
/// must never be marked as a finished video.
///
/// Supports the shapes the built-in sites actually serve:
/// - master playlists (variant picked by the requested quality height,
///   otherwise the highest bandwidth),
/// - MPEG-TS segments (Pornhub / Tangxin), assembled
///   into a `.ts` file the local player's FFmpeg engine plays,
/// - fMP4 segments with an `#EXT-X-MAP` init segment, assembled into a
///   fragmented `.mp4`,
/// - AES-128 segment encryption (`#EXT-X-KEY`, Tangxin), decrypted with
///   the playlist IV or the media sequence number.
///
/// Every request carries the same UA + current-site Referer as playback,
/// plus stored cookies only when they match the request host (login /
/// cf_clearance for the site domain, nothing for unrelated CDNs).
enum HLSDownloader {
    struct Result {
        let fileURL: URL
        let size: Int64
    }

    /// True when the URL points at an HLS playlist rather than a media file.
    /// Most sites end the playlist path in `.m3u8`; some serve the
    /// playlist from `/api/hls/<id>` with no suffix, which must still go
    /// through segment assembly instead of being saved as a text file.
    static func isHLS(_ urlString: String) -> Bool {
        let path = urlString.split(separator: "?").first?.lowercased() ?? ""
        return path.hasSuffix(".m3u8") || path.contains("/api/hls/")
    }

    /// Downloads `playlistURL` into `destinationDirectory` as
    /// `<baseName>.ts` or `<baseName>.mp4` depending on segment type.
    /// `progress` reports (downloadedBytes, estimatedTotalBytes); the total
    /// is an estimate until the last segment lands.
    static func download(
        playlistURL: URL,
        quality: String,
        destinationDirectory: URL,
        baseName: String,
        cookieHeader: @escaping (String) async -> String?,
        progress: @escaping (Int64, Int64) -> Void
    ) async throws -> Result {
        let media = try await resolveMediaPlaylist(
            url: playlistURL,
            quality: quality,
            cookieHeader: cookieHeader,
            depth: 0
        )
        guard !media.segments.isEmpty else { throw URLError(.cannotParseResponse) }

        let isFragmentedMP4 = media.initSegment != nil
        let destination = destinationDirectory
            .appendingPathComponent("\(baseName).\(isFragmentedMP4 ? "mp4" : "ts")")
        let staged = destinationDirectory.appendingPathComponent(".\(baseName).\(UUID().uuidString).part")
        FileManager.default.createFile(atPath: staged.path, contents: nil)
        guard let handle = try? FileHandle(forWritingTo: staged) else {
            throw URLError(.cannotCreateFile)
        }
        var completed = false
        defer {
            try? handle.close()
            if !completed { try? FileManager.default.removeItem(at: staged) }
        }

        var downloaded: Int64 = 0
        var estimatedTotal: Int64 = media.estimatedBytes ?? 0

        func append(_ data: Data) throws {
            try handle.write(contentsOf: data)
            downloaded += Int64(data.count)
            if estimatedTotal < downloaded { estimatedTotal = downloaded }
            progress(downloaded, estimatedTotal)
        }

        if let initSegment = media.initSegment {
            let data = try await fetchSegment(initSegment, cookieHeader: cookieHeader)
            try append(data)
        }

        // Fetch segments with bounded concurrency but write in playlist
        // order, so a slow segment never corrupts the assembly.
        let concurrency = 4
        var nextIndex = 0
        var pending: [Int: Data] = [:]
        var writeIndex = 0
        try await withThrowingTaskGroup(of: (Int, Data).self) { group in
            while nextIndex < min(concurrency, media.segments.count) {
                let index = nextIndex
                nextIndex += 1
                let segment = media.segments[index]
                group.addTask {
                    var data = try await fetchSegment(segment, cookieHeader: cookieHeader)
                    if let key = segment.key {
                        data = try decryptAES128(data, key: key)
                    }
                    return (index, data)
                }
            }
            while let (index, data) = try await group.next() {
                try Task.checkCancellation()
                pending[index] = data
                while let ready = pending.removeValue(forKey: writeIndex) {
                    try append(ready)
                    writeIndex += 1
                    // Refine the total estimate from the average segment
                    // size once a few segments are in.
                    if media.estimatedBytes == nil, writeIndex >= 2 {
                        estimatedTotal = downloaded / Int64(writeIndex) * Int64(media.segments.count)
                    }
                }
                if nextIndex < media.segments.count {
                    let index = nextIndex
                    nextIndex += 1
                    let segment = media.segments[index]
                    group.addTask {
                        var data = try await fetchSegment(segment, cookieHeader: cookieHeader)
                        if let key = segment.key {
                            data = try decryptAES128(data, key: key)
                        }
                        return (index, data)
                    }
                }
            }
        }
        guard writeIndex == media.segments.count else { throw URLError(.cannotParseResponse) }
        try handle.synchronize()
        try handle.close()

        // A real assembled stream is never a few KB; anything tiny means
        // the playlist or an error page slipped through.
        guard downloaded >= 100_000 else { throw URLError(.cannotDecodeContentData) }

        if FileManager.default.fileExists(atPath: destination.path) {
            try FileManager.default.removeItem(at: destination)
        }
        try FileManager.default.moveItem(at: staged, to: destination)
        completed = true
        progress(downloaded, downloaded)
        return Result(fileURL: destination, size: downloaded)
    }

    // MARK: - Playlist parsing

    private struct SegmentKey {
        let keyData: Data
        let iv: Data
    }

    private struct Segment {
        let url: URL
        let byteRange: (offset: Int64, length: Int64)?
        let key: SegmentKey?
    }

    private struct MediaPlaylist {
        let segments: [Segment]
        let initSegment: Segment?
        let estimatedBytes: Int64?
        let duration: Double
    }

    private struct Variant {
        let url: URL
        let bandwidth: Int64
        let height: Int?
    }

    private static func resolveMediaPlaylist(
        url: URL,
        quality: String,
        cookieHeader: @escaping (String) async -> String?,
        depth: Int
    ) async throws -> MediaPlaylist {
        guard depth < 3 else { throw URLError(.cannotParseResponse) }
        let text = try await fetchText(url, cookieHeader: cookieHeader)
        guard text.contains("#EXTM3U") else { throw URLError(.cannotDecodeContentData) }
        let lines = text.components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespaces) }

        if lines.contains(where: { $0.hasPrefix("#EXT-X-STREAM-INF") }) {
            var variants: [Variant] = []
            var pendingAttributes: [String: String]?
            for line in lines {
                if line.hasPrefix("#EXT-X-STREAM-INF") {
                    pendingAttributes = parseAttributes(line)
                } else if let attributes = pendingAttributes, !line.isEmpty, !line.hasPrefix("#") {
                    if let variantURL = URL(string: line, relativeTo: url)?.absoluteURL {
                        let height = attributes["RESOLUTION"]
                            .flatMap { $0.split(separator: "x").last }
                            .flatMap { Int($0) }
                        variants.append(Variant(
                            url: variantURL,
                            bandwidth: Int64(attributes["BANDWIDTH"] ?? "") ?? 0,
                            height: height
                        ))
                    }
                    pendingAttributes = nil
                }
            }
            guard !variants.isEmpty else { throw URLError(.cannotParseResponse) }
            let wantedHeight = Int(quality.filter { $0.isNumber })
            let chosen = variants.first { $0.height == wantedHeight }
                ?? variants.max { $0.bandwidth < $1.bandwidth }!
            var media = try await resolveMediaPlaylist(
                url: chosen.url,
                quality: quality,
                cookieHeader: cookieHeader,
                depth: depth + 1
            )
            if media.estimatedBytes == nil, chosen.bandwidth > 0, media.duration > 0 {
                media = MediaPlaylist(
                    segments: media.segments,
                    initSegment: media.initSegment,
                    estimatedBytes: Int64(Double(chosen.bandwidth) / 8.0 * media.duration),
                    duration: media.duration
                )
            }
            return media
        }

        var segments: [Segment] = []
        var initSegment: Segment?
        var mediaSequence: Int64 = 0
        var duration: Double = 0
        var currentKey: (url: URL, iv: Data?)?
        var keyCache: [URL: Data] = [:]
        var pendingByteRange: (offset: Int64, length: Int64)?
        var lastByteRangeEnd: Int64 = 0

        for line in lines {
            if line.hasPrefix("#EXT-X-MEDIA-SEQUENCE:") {
                mediaSequence = Int64(line.dropFirst("#EXT-X-MEDIA-SEQUENCE:".count)) ?? 0
            } else if line.hasPrefix("#EXTINF:") {
                duration += Double(line.dropFirst("#EXTINF:".count).split(separator: ",").first ?? "") ?? 0
            } else if line.hasPrefix("#EXT-X-KEY:") {
                let attributes = parseAttributes(line)
                if (attributes["METHOD"] ?? "NONE").uppercased() == "AES-128",
                   let uri = attributes["URI"],
                   let keyURL = URL(string: uri, relativeTo: url)?.absoluteURL {
                    currentKey = (keyURL, attributes["IV"].flatMap(parseHexIV))
                } else {
                    currentKey = nil
                }
            } else if line.hasPrefix("#EXT-X-MAP:") {
                let attributes = parseAttributes(line)
                if let uri = attributes["URI"],
                   let mapURL = URL(string: uri, relativeTo: url)?.absoluteURL {
                    initSegment = Segment(
                        url: mapURL,
                        byteRange: attributes["BYTERANGE"].flatMap(parseByteRange),
                        key: nil
                    )
                }
            } else if line.hasPrefix("#EXT-X-BYTERANGE:") {
                pendingByteRange = parseByteRange(String(line.dropFirst("#EXT-X-BYTERANGE:".count)))
            } else if !line.isEmpty, !line.hasPrefix("#") {
                guard let segmentURL = URL(string: line, relativeTo: url)?.absoluteURL else { continue }
                var byteRange = pendingByteRange
                if let range = byteRange, range.offset < 0 {
                    byteRange = (lastByteRangeEnd, range.length)
                }
                if let range = byteRange {
                    lastByteRangeEnd = range.offset + range.length
                }
                pendingByteRange = nil

                var segmentKey: SegmentKey?
                if let currentKey {
                    let keyData: Data
                    if let cached = keyCache[currentKey.url] {
                        keyData = cached
                    } else {
                        keyData = try await fetchData(currentKey.url, cookieHeader: cookieHeader)
                        guard keyData.count == 16 else { throw URLError(.cannotDecodeContentData) }
                        keyCache[currentKey.url] = keyData
                    }
                    let iv = currentKey.iv ?? sequenceIV(mediaSequence + Int64(segments.count))
                    segmentKey = SegmentKey(keyData: keyData, iv: iv)
                }
                segments.append(Segment(url: segmentURL, byteRange: byteRange, key: segmentKey))
            }
        }
        return MediaPlaylist(
            segments: segments,
            initSegment: initSegment,
            estimatedBytes: nil,
            duration: duration
        )
    }

    // MARK: - Fetching

    private static func makeRequest(
        _ url: URL,
        byteRange: (offset: Int64, length: Int64)? = nil,
        cookieHeader: @escaping (String) async -> String?
    ) async -> URLRequest {
        var request = URLRequest(url: url)
        DownloadRequestHeaders.apply(to: &request)
        if let host = url.host, let cookie = await cookieHeader(host), !cookie.isEmpty {
            request.setValue(cookie, forHTTPHeaderField: "Cookie")
        }
        if let byteRange {
            request.setValue(
                "bytes=\(byteRange.offset)-\(byteRange.offset + byteRange.length - 1)",
                forHTTPHeaderField: "Range"
            )
        }
        return request
    }

    private static func fetchData(
        _ url: URL,
        byteRange: (offset: Int64, length: Int64)? = nil,
        cookieHeader: @escaping (String) async -> String?
    ) async throws -> Data {
        let request = await makeRequest(url, byteRange: byteRange, cookieHeader: cookieHeader)
        let (data, response) = try await URLSession.shared.data(for: request)
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw URLError(.badServerResponse)
        }
        let mime = http.mimeType?.lowercased() ?? ""
        guard !mime.hasPrefix("text/html"), mime != "application/json" else {
            throw URLError(.cannotDecodeContentData)
        }
        guard !data.isEmpty else { throw URLError(.zeroByteResource) }
        return data
    }

    private static func fetchText(
        _ url: URL,
        cookieHeader: @escaping (String) async -> String?
    ) async throws -> String {
        let data = try await fetchData(url, cookieHeader: cookieHeader)
        guard let text = String(data: data, encoding: .utf8) else {
            throw URLError(.cannotDecodeContentData)
        }
        return text
    }

    private static func fetchSegment(
        _ segment: Segment,
        cookieHeader: @escaping (String) async -> String?
    ) async throws -> Data {
        try await fetchData(segment.url, byteRange: segment.byteRange, cookieHeader: cookieHeader)
    }

    // MARK: - Crypto / parsing helpers

    private static func decryptAES128(_ data: Data, key: SegmentKey) throws -> Data {
        var output = Data(count: data.count + kCCBlockSizeAES128)
        let outputCapacity = output.count
        var outputLength = 0
        let status = data.withUnsafeBytes { input in
            key.keyData.withUnsafeBytes { keyBytes in
                key.iv.withUnsafeBytes { ivBytes in
                    output.withUnsafeMutableBytes { outputBytes in
                        CCCrypt(
                            CCOperation(kCCDecrypt),
                            CCAlgorithm(kCCAlgorithmAES),
                            CCOptions(kCCOptionPKCS7Padding),
                            keyBytes.baseAddress, kCCKeySizeAES128,
                            ivBytes.baseAddress,
                            input.baseAddress, data.count,
                            outputBytes.baseAddress, outputCapacity,
                            &outputLength
                        )
                    }
                }
            }
        }
        guard status == kCCSuccess else { throw URLError(.cannotDecodeContentData) }
        output.count = outputLength
        return output
    }

    private static func sequenceIV(_ sequence: Int64) -> Data {
        var iv = Data(count: 16)
        var value = UInt64(bitPattern: sequence).bigEndian
        withUnsafeBytes(of: &value) { bytes in
            iv.replaceSubrange(8..<16, with: bytes)
        }
        return iv
    }

    private static func parseHexIV(_ raw: String) -> Data? {
        var hex = raw.trimmingCharacters(in: .whitespaces)
        if hex.lowercased().hasPrefix("0x") { hex = String(hex.dropFirst(2)) }
        guard hex.count == 32 else { return nil }
        var data = Data()
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            guard let byte = UInt8(hex[index..<next], radix: 16) else { return nil }
            data.append(byte)
            index = next
        }
        return data
    }

    private static func parseByteRange(_ raw: String) -> (offset: Int64, length: Int64)? {
        let parts = raw.split(separator: "@")
        guard let length = Int64(parts.first ?? "") else { return nil }
        let offset = parts.count > 1 ? (Int64(parts[1]) ?? -1) : -1
        return (offset, length)
    }

    /// Parses `KEY=value,KEY="quoted,value"` attribute lists from playlist
    /// tags such as `#EXT-X-STREAM-INF:` / `#EXT-X-KEY:` / `#EXT-X-MAP:`.
    private static func parseAttributes(_ line: String) -> [String: String] {
        guard let colon = line.firstIndex(of: ":") else { return [:] }
        let body = line[line.index(after: colon)...]
        var attributes: [String: String] = [:]
        var current = ""
        var inQuotes = false
        var parts: [String] = []
        for character in body {
            if character == "\"" { inQuotes.toggle() }
            if character == ",", !inQuotes {
                parts.append(current)
                current = ""
            } else {
                current.append(character)
            }
        }
        if !current.isEmpty { parts.append(current) }
        for part in parts {
            let pair = part.split(separator: "=", maxSplits: 1)
            guard pair.count == 2 else { continue }
            let key = pair[0].trimmingCharacters(in: .whitespaces).uppercased()
            let value = pair[1].trimmingCharacters(in: CharacterSet(charactersIn: " \""))
            attributes[key] = value
        }
        return attributes
    }
}

