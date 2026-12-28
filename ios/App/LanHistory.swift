import CryptoKit
import Darwin
import Foundation
import Network

// Network.framework owns Bonjour and TCP. Only the WebView writes the user store.
final class LanHistory {
  typealias Reply = ([String: Any]?) -> Void
  var notifyWeb: ((String) -> Void)?
  private let queue = DispatchQueue(label: "app.panda.history")
  private let name = "Panda-" + UUID().uuidString.lowercased().replacingOccurrences(of: "-", with: "").prefix(16)
  private let type = "_panda-watch._tcp"
  private var listener: NWListener?
  private var browser: NWBrowser?
  private var transfers: [UUID: HistoryTransfer] = [:]
  private var pending: [String: (data: String?, finish: (String?) -> Void)] = [:]
  private var completion: Reply?

  private var parameters: NWParameters {
    let params = NWParameters.tcp
    (params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
    params.prohibitedInterfaceTypes = [.cellular, .loopback]
    return params
  }

  func request(_ fields: [String: Any], reply: @escaping Reply) {
    queue.async {
      let id = fields["id"] as? String ?? ""
      switch fields["action"] as? String {
      case "start":
        do { try self.start(); reply([:]) } catch { reply(nil) }
      case "stop":
        self.close()
        reply([:])
      case "sync":
        guard self.listener != nil, self.completion == nil else { reply(nil); return }
        self.completion = reply
        self.discover()
      case "read":
        guard let request = self.pending[id] else { reply(nil); return }
        if let data = request.data { reply(["data": data]) } else { reply([:]) }
      case "reply":
        guard let request = self.pending.removeValue(forKey: id) else { reply(nil); return }
        request.finish(fields["data"] as? String)
        reply([:])
      default: reply(nil)
      }
    }
  }

  func stop() { queue.async { self.close() } }

  private func close() {
    listener?.cancel()
    listener = nil
    browser?.cancel()
    browser = nil
    finish(nil)
    for transfer in Array(transfers.values) { transfer.finish(false) }
    pending.removeAll()
  }

  private func start() throws {
    guard listener == nil else { return }
    let server = try NWListener(using: parameters)
    server.service = NWListener.Service(name: String(name), type: type)
    server.newConnectionHandler = { [weak self, weak server] connection in
      guard let self = self, let server = server, self.listener === server,
            self.transfers.count < 8 else { connection.cancel(); return }
      self.transfer(connection, client: false) { _ in }
    }
    server.stateUpdateHandler = { [weak self, weak server] state in
      guard let self = self, let server = server, self.listener === server else { return }
      if case .failed = state { self.close() }
    }
    listener = server
    server.start(queue: queue)
  }

  private func discover() {
    let scan = NWBrowser(for: .bonjour(type: type, domain: "local."), using: parameters)
    browser = scan
    scan.start(queue: queue)
    queue.asyncAfter(deadline: .now() + 3.5) { [weak self, weak scan] in
      guard let self = self, let scan = scan, self.browser === scan else { return }
      self.browser = nil
      defer { scan.cancel() }
      guard case .ready = scan.state else { self.finish(nil); return }
      var peers: [String: NWEndpoint] = [:]
      for result in scan.browseResults {
        guard case let .service(name, _, _, _) = result.endpoint,
              name != self.name, name.range(of: "^Panda-[a-f0-9]{16}$", options: .regularExpression) != nil else { continue }
        peers[name] = result.endpoint
        if peers.count == 12 { break }
      }
      self.run(Array(peers.values), total: peers.count, first: true)
    }
  }

  private func finish(_ result: [String: Any]?) {
    let reply = completion
    completion = nil
    reply?(result)
  }

  private func run(_ peers: [NWEndpoint], total: Int, first: Bool) {
    if peers.isEmpty { finish(["synced": 0, "failed": total]); return }
    var remaining = peers.count
    var done: [NWEndpoint] = []
    for endpoint in peers {
      transfer(NWConnection(to: endpoint, using: parameters), client: true) { [weak self] ok in
        guard let self = self, self.completion != nil else { return }
        if ok { done.append(endpoint) }
        remaining -= 1
        if remaining != 0 { return }
        if first && done.count > 1 { self.run(done, total: total, first: false) }
        else { self.finish(["synced": done.count, "failed": total - done.count]) }
      }
    }
  }

  private func transfer(_ connection: NWConnection, client: Bool, done: @escaping (Bool) -> Void) {
    let id = UUID()
    let transfer = HistoryTransfer(connection: connection, client: client)
    transfers[id] = transfer
    transfer.merge = { [weak self] data, callback in
      guard let self = self, self.transfers[id] != nil else { callback(nil); return }
      self.pending[id.uuidString] = (data, callback)
      self.notifyWeb?(id.uuidString)
    }
    transfer.done = { [weak self] ok in
      self?.pending.removeValue(forKey: id.uuidString)
      self?.transfers.removeValue(forKey: id)
      done(ok)
    }
    transfer.start(queue: queue)
  }
}

private final class HistoryTransfer {
  private let connection: NWConnection
  private let client: Bool
  private let magic = Data("PWH1".utf8)
  private let limit = 3 * 1024 * 1024 + 28
  private let pair = P256.KeyAgreement.PrivateKey()
  var merge: ((String?, @escaping (String?) -> Void) -> Void)?
  var done: ((Bool) -> Void)?

  init(connection: NWConnection, client: Bool) {
    self.connection = connection
    self.client = client
  }

  private static func onLink(_ endpoint: NWEndpoint?) -> Bool {
    guard case let .hostPort(.ipv4(ip), _)? = endpoint else { return false }
    let octets = [UInt8](ip.rawValue)
    guard octets[0] == 10 || (octets[0] == 192 && octets[1] == 168) ||
      (octets[0] == 172 && (16...31).contains(octets[1])) else { return false }
    var interfaces: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&interfaces) == 0 else { return false }
    defer { freeifaddrs(interfaces) }
    var cursor = interfaces
    while let current = cursor {
      let info = current.pointee
      cursor = info.ifa_next
      guard String(cString: info.ifa_name).hasPrefix("en"), info.ifa_flags & UInt32(IFF_UP) != 0,
            let address = info.ifa_addr, let mask = info.ifa_netmask,
            Int32(address.pointee.sa_family) == AF_INET else { continue }
      func bytes(_ pointer: UnsafeMutablePointer<sockaddr>) -> [UInt8] {
        pointer.withMemoryRebound(to: sockaddr_in.self, capacity: 1) {
          withUnsafeBytes(of: $0.pointee.sin_addr) { Array($0) }
        }
      }
      let local = bytes(address)
      let subnet = bytes(mask)
      if (0..<4).allSatisfy({ ((octets[$0] ^ local[$0]) & subnet[$0]) == 0 }) { return true }
    }
    return false
  }

  func start(queue: DispatchQueue) {
    queue.asyncAfter(deadline: .now() + 12) { [weak self] in self?.finish(false) }
    connection.stateUpdateHandler = { [weak self] state in
      guard let self = self else { return }
      switch state {
      case .ready:
        guard Self.onLink(self.connection.currentPath?.remoteEndpoint ?? self.connection.endpoint) else {
          self.finish(false); return
        }
        self.connection.stateUpdateHandler = nil
        self.handshake()
      case .failed, .cancelled: self.finish(false)
      default: break
      }
    }
    connection.start(queue: queue)
  }

  func finish(_ ok: Bool) {
    let callback = done
    done = nil
    merge = nil
    connection.cancel()
    callback?(ok)
  }

  private func read(_ count: Int, then: @escaping (Data) -> Void) {
    connection.receive(minimumIncompleteLength: count, maximumLength: count) { [weak self] data, _, _, error in
      guard let self = self, self.done != nil else { return }
      guard error == nil, let data = data, data.count == count else { self.finish(false); return }
      then(data)
    }
  }

  private func write(_ data: Data, then: @escaping () -> Void) {
    connection.send(content: data, completion: .contentProcessed { [weak self] error in
      guard let self = self, self.done != nil else { return }
      if error == nil { then() } else { self.finish(false) }
    })
  }

  private func handshake() {
    let mine = pair.publicKey.x963Representation
    let hello = magic + mine
    let receive = {
      self.read(69) { header in
        do {
          let peer = Data(header.dropFirst(4))
          guard header.prefix(4) == self.magic, peer != mine else { self.finish(false); return }
          let remote = try P256.KeyAgreement.PublicKey(x963Representation: peer)
          let shared = try self.pair.sharedSecretFromKeyAgreement(with: remote)
          let key = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: self.magic,
            sharedInfo: self.client ? mine + peer : peer + mine, outputByteCount: 32)
          if self.client {
            self.merge?(nil) { data in self.send(data, key: key) { self.receive(key) } }
          } else {
            self.write(hello) { self.receive(key) }
          }
        } catch { self.finish(false) }
      }
    }
    if client { write(hello, then: receive) } else { receive() }
  }

  private func send(_ json: String?, key: SymmetricKey, then: @escaping () -> Void) {
    do {
      guard let json = json, let body = try AES.GCM.seal(Data(json.utf8), using: key,
        authenticating: Data([client ? 1 : 2])).combined, body.count <= limit else { finish(false); return }
      var length = UInt32(body.count).bigEndian
      write(withUnsafeBytes(of: &length) { Data($0) } + body, then: then)
    } catch { finish(false) }
  }

  private func receive(_ key: SymmetricKey) {
    read(4) { size in
      let length = size.reduce(0) { ($0 << 8) | Int($1) }
      guard (30...self.limit).contains(length) else { self.finish(false); return }
      self.read(length) { body in
        do {
          let box = try AES.GCM.SealedBox(combined: body)
          let data = try AES.GCM.open(box, using: key, authenticating: Data([self.client ? 2 : 1]))
          guard let json = String(data: data, encoding: .utf8) else { self.finish(false); return }
          self.merge?(json) { result in
            if self.client { self.finish(result != nil) }
            else { self.send(result, key: key) { self.finish(true) } }
          }
        } catch { self.finish(false) }
      }
    }
  }
}
