// A response body in chunks, with backpressure: the transfer pauses while the reader is behind.
import Foundation

final class ChunkStream: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var chunks: [Data] = [], buffered = 0, suspended = false
    private var done = false, failure: Error?
    private var response: URLResponse?
    private var waiting: CheckedContinuation<Void, Never>?
    private var task: URLSessionDataTask!
    private let redirect: (HTTPURLResponse, URLRequest) async -> URLRequest?

    private init(redirect: @escaping (HTTPURLResponse, URLRequest) async -> URLRequest?) { self.redirect = redirect }

    /// Returns once the headers are in.
    static func open(_ session: URLSession, _ request: URLRequest, redirect: @escaping (HTTPURLResponse, URLRequest) async -> URLRequest?) async throws -> (ChunkStream, HTTPURLResponse) {
        let s = ChunkStream(redirect: redirect)
        s.task = session.dataTask(with: request)
        s.task.delegate = s
        s.task.resume()
        while true {
            if Task.isCancelled { s.cancel(); throw CancellationError() }
            let (r, f, d) = s.state()
            if let h = r as? HTTPURLResponse { return (s, h) }
            if let f { throw f }
            if d { throw URLError(.badServerResponse) }
            await s.wait()
        }
    }
    private func state() -> (URLResponse?, Error?, Bool) { lock.lock(); defer { lock.unlock() }; return (response, failure, done) }

    /// The next piece, or nil at the end.
    func next() async throws -> Data? {
        while true {
            if Task.isCancelled { cancel(); throw CancellationError() }
            let (piece, f, d) = take()
            if let piece { return piece }
            if let f { throw f }
            if d { return nil }
            await wait()
        }
    }
    private func take() -> (Data?, Error?, Bool) {
        lock.lock(); defer { lock.unlock() }
        if !chunks.isEmpty {
            let c = chunks.removeFirst(); buffered -= c.count
            if suspended && buffered < 2 << 20 { suspended = false; task.resume() }
            return (c, nil, false)
        }
        return (nil, failure, done)
    }
    private func wait() async {
        await withTaskCancellationHandler {
            await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
                lock.lock()
                if !chunks.isEmpty || done || Task.isCancelled { lock.unlock(); k.resume(); return }
                if response != nil && waitingForHeaders { waitingForHeaders = false; lock.unlock(); k.resume(); return }
                waiting = k
                lock.unlock()
            }
        } onCancel: { self.wake() }
    }
    private var waitingForHeaders = true
    private func wake() { lock.lock(); let k = waiting; waiting = nil; lock.unlock(); k?.resume() }
    func cancel() { task.cancel() }

    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive r: URLResponse, completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        lock.lock(); response = r; lock.unlock(); wake(); completionHandler(.allow)
    }
    func urlSession(_ s: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        chunks.append(data); buffered += data.count
        if buffered > 8 << 20 && !suspended { suspended = true; task.suspend() }
        lock.unlock(); wake()
    }
    func urlSession(_ s: URLSession, task: URLSessionTask, didCompleteWithError e: Error?) {
        lock.lock(); done = true; failure = e; if response == nil { response = task.response }; lock.unlock(); wake()
    }
    func urlSession(_ s: URLSession, task: URLSessionTask, willPerformHTTPRedirection r: HTTPURLResponse, newRequest q: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        Task { completionHandler(await self.redirect(r, q)) }
    }
}

extension Http {
    func stream(_ request: URLRequest) async throws -> (ChunkStream, HTTPURLResponse) {
        try await ChunkStream.open(session, request) { r, q in await self.store(r); return await self.prepare(q) }
    }
}
