import SwiftUI
import UIKit
import CommonCrypto
import ImageIO
import Nuke
import NukeUI

struct CachedRemoteImage: View {
    let urlString: String?
    let contentMode: ContentMode
    let resizeWidth: CGFloat?

    @State private var retryAttempt = 0

    private static let retryDelays: [UInt64] = [
        500_000_000,
        1_500_000_000,
        3_000_000_000,
    ]

    init(
        urlString: String?,
        contentMode: ContentMode = .fill,
        resizeWidth: CGFloat? = nil
    ) {
        self.urlString = urlString
        self.contentMode = contentMode
        self.resizeWidth = resizeWidth
    }

    var body: some View {
        if let urlString, urlString.lowercased().contains(".bnc") {
            // 糖心Vlog covers/avatars are AES-128-ECB encrypted JPEGs
            // served as .bnc; the image pipeline cannot decode them.
            EncryptedCoverImage(urlString: urlString, contentMode: contentMode)
        } else {
            nukeImage
        }
    }

    private var nukeImage: some View {
        LazyImage(request: imageRequest) { state in
            if let image = state.image {
                image
                    .resizable()
                    .aspectRatio(contentMode: contentMode)
            } else {
                Color(.tertiarySystemFill)
                    .overlay {
                        if state.error != nil && retryAttempt >= Self.retryDelays.count {
                            Image(systemName: "photo")
                                .foregroundStyle(.secondary)
                                .accessibilityHidden(true)
                        }
                    }
                    .task(id: RetryTaskID(attempt: retryAttempt, hasError: state.error != nil)) {
                        guard state.error != nil,
                              retryAttempt < Self.retryDelays.count else {
                            return
                        }

                        try? await Task.sleep(
                            nanoseconds: Self.retryDelays[retryAttempt]
                        )
                        guard !Task.isCancelled else { return }
                        retryAttempt += 1
                    }
            }
        }
        .id(retryAttempt)
        .onChange(of: urlString) { _ in
            if retryAttempt != 0 {
                retryAttempt = 0
            }
        }
    }

    private struct RetryTaskID: Equatable {
        let attempt: Int
        let hasError: Bool
    }

    private var imageRequest: ImageRequest? {
        RemoteImageRequestFactory.request(urlString: urlString, resizeWidth: resizeWidth)
    }
}

/// Builds image requests carrying the current site's Referer and a mobile
/// Safari user agent. Several sites' cover CDNs reject requests without a
/// same-site Referer, so every cover load (including prefetch) goes through
/// here instead of a bare URL request.
enum RemoteImageRequestFactory {
    static let userAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

    static func request(urlString: String?, resizeWidth: CGFloat? = nil) -> ImageRequest? {
        guard let urlString, let url = normalizedURL(urlString) else { return nil }
        return request(url: url, resizeWidth: resizeWidth)
    }

    static func request(url: URL, resizeWidth: CGFloat? = nil) -> ImageRequest {
        var urlRequest = URLRequest(url: url)
        urlRequest.setValue(AppDomain.imageRefererURL, forHTTPHeaderField: "Referer")
        urlRequest.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        // No explicit width still caps decode at 720: full-size
        // covers/avatars decoded at native resolution cost main-
        // thread hitches for no visible gain at card sizes.
        return ImageRequest(
            urlRequest: urlRequest,
            processors: [.resize(width: resizeWidth ?? 720)])
    }

    private static func normalizedURL(_ raw: String) -> URL? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "&amp;", with: "&")
        if let url = URL(string: trimmed) { return url }
        let encoded = trimmed.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed)
        return encoded.flatMap(URL.init(string:))
    }
}


/// Decrypts 糖心Vlog `.bnc` covers (AES-128-ECB, fixed key, JPEG
/// inside) with a small in-memory cache.
private struct EncryptedCoverImage: View {
    let urlString: String
    let contentMode: ContentMode
    @State private var image: UIImage?

    var body: some View {
        Group {
            if let image {
                Image(uiImage: image)
                    .resizable()
                    .aspectRatio(contentMode: contentMode)
            } else {
                Color(.tertiarySystemFill)
            }
        }
        .task(id: urlString) {
            for round in 0..<4 {
                if round > 0 {
                    try? await Task.sleep(nanoseconds: UInt64(round) * 1_500_000_000)
                }
                if Task.isCancelled { return }
                image = await BncCoverLoader.shared.image(for: urlString)
                if image != nil { return }
            }
        }
    }
}

private actor BncCoverLoader {
    static let shared = BncCoverLoader()
    private var cache: [String: UIImage] = [:]
    private var order: [String] = []
    private var inFlight: [String: Task<UIImage?, Never>] = [:]
    // Covers are ~450 KB each and a home grid asks for dozens at
    // once; unbounded concurrency through the device proxy starves
    // every request past its timeout and the whole grid stays grey.
    private var running = 0
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func image(for urlString: String) async -> UIImage? {
        if let cached = cache[urlString] { return cached }
        if let task = inFlight[urlString] { return await task.value }
        let task = Task { await self.load(urlString) }
        inFlight[urlString] = task
        let image = await task.value
        inFlight[urlString] = nil
        return image
    }

    private func acquire() async {
        if running < 4 {
            running += 1
            return
        }
        await withCheckedContinuation { waiters.append($0) }
    }

    private func release() {
        if waiters.isEmpty {
            running -= 1
        } else {
            waiters.removeFirst().resume()
        }
    }

    private func load(_ urlString: String) async -> UIImage? {
        if let disk = Self.diskImage(for: urlString) {
            store(disk, for: urlString)
            return disk
        }
        guard let url = URL(string: urlString) else { return nil }
        await acquire()
        defer { release() }
        // Covers are ~450 KB encrypted JPEGs on CloudFront; a home
        // grid asks for dozens at once through the device proxy, so
        // retry transient failures instead of leaving the card grey
        // forever, and downscale before caching (cards show ~180pt).
        for attempt in 0..<3 {
            if attempt > 0 {
                try? await Task.sleep(nanoseconds: UInt64(attempt) * 800_000_000)
            }
            var request = URLRequest(url: url, timeoutInterval: 30)
            request.setValue("Dart/3.12 (dart:io)", forHTTPHeaderField: "User-Agent")
            guard let (data, response) = try? await URLSession.shared.data(for: request),
                  (response as? HTTPURLResponse)?.statusCode == 200,
                  let plain = Self.decrypt(data),
                  let image = Self.downscaled(plain) else {
                continue
            }
            store(image, for: urlString)
            Self.writeDisk(image, for: urlString)
            return image
        }
        return nil
    }

    private func store(_ image: UIImage, for urlString: String) {
        if cache[urlString] == nil { order.append(urlString) }
        cache[urlString] = image
        if order.count > 120 {
            cache.removeValue(forKey: order.removeFirst())
        }
    }

    private static func diskURL(for urlString: String) -> URL? {
        guard let dir = FileManager.default.urls(
            for: .cachesDirectory, in: .userDomainMask
        ).first else { return nil }
        var hash: UInt64 = 1469598103934665603
        for byte in urlString.utf8 {
            hash = (hash ^ UInt64(byte)) &* 1099511628211
        }
        return dir.appendingPathComponent("bnc-cover-\(hash).jpg")
    }

    private static func diskImage(for urlString: String) -> UIImage? {
        guard let file = diskURL(for: urlString),
              let data = try? Data(contentsOf: file) else { return nil }
        return downscaled(data)
    }

    private static func writeDisk(_ image: UIImage, for urlString: String) {
        guard let file = diskURL(for: urlString),
              let data = image.jpegData(compressionQuality: 0.8) else { return }
        try? data.write(to: file, options: .atomic)
        trimDiskCacheIfNeeded()
    }

    /// 50 MB cap for decrypted .bnc covers, evicted oldest-first
    /// on a background queue (the directory grew unbounded and
    /// every cache scan / defaults flush paid for it).
    private static let diskCacheLimit = 50 * 1024 * 1024
    private static let trimQueue = DispatchQueue(
        label: "bnc-cover-trim", qos: .utility)
    private nonisolated(unsafe) static var lastTrim: Date?

    private static func trimDiskCacheIfNeeded() {
        let now = Date()
        if let lastTrim, now.timeIntervalSince(lastTrim) < 60 { return }
        lastTrim = now
        trimQueue.async {
            guard let dir = FileManager.default.urls(
                for: .cachesDirectory, in: .userDomainMask).first,
                  let files = try? FileManager.default.contentsOfDirectory(
                    at: dir, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey])
            else { return }
            var covers: [(url: URL, size: Int, modified: Date)] = []
            var total = 0
            for file in files where file.lastPathComponent.hasPrefix("bnc-cover-") {
                let values = try? file.resourceValues(
                    forKeys: [.fileSizeKey, .contentModificationDateKey])
                let size = values?.fileSize ?? 0
                total += size
                covers.append((file, size, values?.contentModificationDate ?? .distantPast))
            }
            guard total > diskCacheLimit else { return }
            for cover in covers.sorted(by: { $0.modified < $1.modified }) {
                if total <= diskCacheLimit { break }
                try? FileManager.default.removeItem(at: cover.url)
                total -= cover.size
            }
        }
    }

    private static func downscaled(_ data: Data) -> UIImage? {
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 640,
            kCGImageSourceCreateThumbnailWithTransform: true,
        ]
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            return UIImage(data: data)
        }
        return UIImage(cgImage: cgImage)
    }

    private static func decrypt(_ data: Data) -> Data? {
        let key = Array("525202f9149e061d".utf8)
        var out = Data(count: data.count + kCCBlockSizeAES128)
        var outLength = 0
        let status = data.withUnsafeBytes { input in
            out.withUnsafeMutableBytes { output in
                CCCrypt(
                    CCOperation(kCCDecrypt),
                    CCAlgorithm(kCCAlgorithmAES),
                    CCOptions(kCCOptionECBMode | kCCOptionPKCS7Padding),
                    key, key.count,
                    nil,
                    input.baseAddress, data.count,
                    output.baseAddress, output.count,
                    &outLength
                )
            }
        }
        guard status == kCCSuccess else { return nil }
        out.count = outLength
        return out
    }
}
