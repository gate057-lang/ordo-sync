import Foundation
import SwiftData
import CryptoKit
import os
#if os(iOS)
import UIKit
#else
import AppKit
#endif

// Teams über Cloud-Grenzen (docs/TEAM-RELAY.md): Ende-zu-Ende verschlüsselter Austausch über den Ordo-Vermittler.
// Der Schlüssel steht nur im Einladungslink (nach „#“) und auf den Geräten; der Server sieht nur verschlüsselte Daten.
// Format und Verschlüsselung genau wie in der Android-/Windows-App (RelayClient.kt).

/// Ein Team dieses Geräts (gespeichert in UserDefaults „relayTeams“ als JSON, Feldnamen wie in der Android-App).
struct RelayTeam: Codable, Equatable {
    var teamId: String
    /// Teamschlüssel, base64url ohne Auffüllung (32 Byte).
    var key: String
    var name: String
    /// Seiten-uid der obersten Team-Seite auf diesem Gerät.
    var rootUid: String
    /// Letzte gelesene Folgenummer des Vermittlers.
    var since: Int64 = 0
    /// Eigene Mitglieds-Kennung in diesem Team.
    var memberId: String = RelayCrypto.randomId(12)
    var owner: Bool = false

    init(teamId: String, key: String, name: String, rootUid: String, since: Int64 = 0, memberId: String = RelayCrypto.randomId(12), owner: Bool = false) {
        self.teamId = teamId; self.key = key; self.name = name; self.rootUid = rootUid
        self.since = since; self.memberId = memberId; self.owner = owner
    }

    private enum CodingKeys: String, CodingKey { case teamId, key, name, rootUid, since, memberId, owner }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        teamId = try c.decode(String.self, forKey: .teamId)
        key = try c.decode(String.self, forKey: .key)
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        rootUid = try c.decodeIfPresent(String.self, forKey: .rootUid) ?? ""
        since = try c.decodeIfPresent(Int64.self, forKey: .since) ?? 0
        memberId = try c.decodeIfPresent(String.self, forKey: .memberId) ?? RelayCrypto.randomId(12)
        owner = try c.decodeIfPresent(Bool.self, forKey: .owner) ?? false
    }

    var inviteLink: String { RelayLink.make(teamId: teamId, key: key, name: name) }
}

/// Ein Mitglied (Klartext des Datensatzes „m:<id>“).
struct RelayMember: Codable, Equatable, Identifiable {
    var id: String
    var name: String
    /// „ios“, „macos“, „android“ oder „windows“.
    var platform: String
    /// „icloud“ oder „gdrive“.
    var storage: String
    /// Beitritt in Millisekunden seit 1970.
    var joinedAt: Int64
    /// „owner“ oder „member“.
    var role: String = "member"

    init(id: String, name: String, platform: String, storage: String, joinedAt: Int64, role: String = "member") {
        self.id = id; self.name = name; self.platform = platform; self.storage = storage; self.joinedAt = joinedAt; self.role = role
    }

    private enum CodingKeys: String, CodingKey { case id, name, platform, storage, joinedAt, role }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        platform = try c.decodeIfPresent(String.self, forKey: .platform) ?? ""
        storage = try c.decodeIfPresent(String.self, forKey: .storage) ?? ""
        joinedAt = try c.decodeIfPresent(Int64.self, forKey: .joinedAt) ?? 0
        role = try c.decodeIfPresent(String.self, forKey: .role) ?? "member"
    }

    var isOwner: Bool { role == "owner" }
}

enum RelayError: LocalizedError {
    case http(Int), invalidLink, badKey, unknownTeam

    var errorDescription: String? {
        switch self {
        case .http(let code): String(localized: "Team-Vermittler: HTTP \(code)", comment: "Fehler beim Austausch mit dem Team-Vermittler")
        case .invalidLink: String(localized: "Das ist kein gültiger Team-Einladungslink.")
        case .badKey: String(localized: "Das ist kein gültiger Team-Einladungslink.")
        case .unknownTeam: String(localized: "Dieses Team ist auf diesem Gerät nicht bekannt.")
        }
    }
}

// MARK: - Verschlüsselung

enum RelayCrypto {
    static func randomBytes(_ n: Int) -> Data {
        var g = SystemRandomNumberGenerator()   // auf Apple-Systemen kryptografisch sicher
        return Data((0..<n).map { _ in UInt8.random(in: .min ... .max, using: &g) })
    }

    static func randomId(_ bytes: Int = 16) -> String { b64url(randomBytes(bytes)) }
    static func newKey() -> String { randomId(32) }

    static func b64url(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    static func b64urlDecode(_ s: String) -> Data? {
        var t = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while t.count % 4 != 0 { t += "=" }
        return Data(base64Encoded: t)
    }

    private static func symmetricKey(_ key: String) throws -> SymmetricKey {
        guard let k = b64urlDecode(key), k.count == 32 else { throw RelayError.badKey }
        return SymmetricKey(data: k)
    }

    /// Zugangsnachweis gegenüber dem Server: base64url(HMAC-SHA256(schlüssel, "ordo-relay-auth:" + teamId)).
    static func auth(key: String, teamId: String) throws -> String {
        let k = try symmetricKey(key)
        let mac = HMAC<SHA256>.authenticationCode(for: Data("ordo-relay-auth:\(teamId)".utf8), using: k)
        return b64url(Data(mac))
    }

    /// Das speichert der Server: SHA-256 des Zugangsnachweises (hex, Kleinbuchstaben).
    static func authHash(_ auth: String) -> String {
        SHA256.hash(data: Data(auth.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    /// base64(nonce 12 Byte ‖ AES-256-GCM-Geheimtext ‖ Prüfwert 16 Byte) – genau das Format von `SealedBox.combined`.
    static func encrypt(key: String, plain: Data) throws -> String {
        let k = try symmetricKey(key)
        let sealed = try AES.GCM.seal(plain, using: k, nonce: AES.GCM.Nonce())
        guard let combined = sealed.combined else { throw RelayError.badKey }
        return combined.base64EncodedString()
    }

    static func decrypt(key: String, data: String) -> Data? {
        guard let k = try? symmetricKey(key), let all = Data(base64Encoded: data),
              let box = try? AES.GCM.SealedBox(combined: all) else { return nil }
        return try? AES.GCM.open(box, using: k)
    }
}

// MARK: - Einladungslink

/// https://ordo.moducura.de/t/<teamId>#<schlüssel>.<teamname> (der Teil nach „#“ geht nie an einen Server).
enum RelayLink {
    static let base = "https://ordo.moducura.de/t/"
    /// Zeichen, die Javas URLEncoder unverändert lässt (Leerzeichen wird dort „+“ und danach „%20“).
    private static let unreserved = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.-*_")

    static func encode(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: unreserved) ?? s }

    static func make(teamId: String, key: String, name: String) -> String {
        base + teamId + "#" + key + "." + encode(name)
    }

    /// Erkennt https://ordo.moducura.de/t/…, ordo://team/… und „ordo-team:…“.
    static func parse(_ input: String) -> (teamId: String, key: String, name: String)? {
        var s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let prefix = [base, "ordo://team/", "ordo-team:"].first(where: { s.hasPrefix($0) }) else { return nil }
        s = String(s.dropFirst(prefix.count))
        let parts = s.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)
        let teamId = String(parts[0])
        let frag = parts.count > 1 ? String(parts[1]) : ""
        guard !teamId.trimmingCharacters(in: .whitespaces).isEmpty, !frag.trimmingCharacters(in: .whitespaces).isEmpty else { return nil }
        let kp = frag.split(separator: ".", maxSplits: 1, omittingEmptySubsequences: false)
        let key = String(kp[0])
        let rawName = kp.count > 1 ? String(kp[1]) : ""
        let name = rawName.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? rawName
        guard key.count >= 40 else { return nil }
        return (teamId, key, name)
    }

    static func isTeamLink(_ input: String) -> Bool { parse(input) != nil }
}

extension Notification.Name {
    /// Teams oder Mitglieder des Vermittlers haben sich geändert (für die Oberfläche).
    static let ordoRelayChanged = Notification.Name("ordoRelayChanged")
}

// MARK: - Abgleich

/// Gleicht Team-Seiten über den Vermittler ab – unabhängig vom eigenen Speicherort (iCloud oder Google Drive).
/// Team-Seiten sind normale eigene Seiten und landen zusätzlich über CloudSync/DriveSync im eigenen Speicher.
@MainActor
final class RelaySync {
    static var shared: RelaySync?

    static let baseURL = "https://ordo.moducura.de/relay"

    private let container: ModelContainer
    private let log = Logger(subsystem: "com.e472d4wgb2.ordo", category: "relay")
    private var observer: NSObjectProtocol?
    private var applyingRemote = false
    private var suppressDeletes = false
    private var busy = false
    private let d = UserDefaults.standard
    private(set) var lastError: String?

    init(container: ModelContainer) {
        self.container = container
        Self.shared = self
        observer = NotificationCenter.default.addObserver(forName: ModelContext.didSave, object: nil, queue: .main) { [weak self] note in
            MainActor.assumeIsolated { self?.handleLocalSave(note) }
        }
    }

    // MARK: Lokaler Stand

    /// Teams dieses Geräts (Schlüssel nur lokal).
    private(set) var teams: [RelayTeam] {
        get {
            guard let s = d.string(forKey: "relayTeams"), let data = s.data(using: .utf8) else { return [] }
            return (try? JSONDecoder().decode([RelayTeam].self, from: data)) ?? []
        }
        set {
            if let data = try? JSONEncoder().encode(newValue), let s = String(data: data, encoding: .utf8) { d.set(s, forKey: "relayTeams") }
            notifyChanged()
        }
    }

    /// Team-Seiten, die noch an den Vermittler gehen (Seiten-uid).
    private var relayDirty: Set<String> {
        get { Set(d.stringArray(forKey: "relayDirty") ?? []) }
        set { d.set(Array(newValue), forKey: "relayDirty") }
    }

    /// Gelöschte Team-Seiten: „teamId|uid“.
    private var relayDeleted: Set<String> {
        get { Set(d.stringArray(forKey: "relayDeleted") ?? []) }
        set { d.set(Array(newValue), forKey: "relayDeleted") }
    }

    private func notifyChanged() {
        NotificationCenter.default.post(name: .ordoRelayChanged, object: nil)
    }

    private func update(_ t: RelayTeam) {
        teams = teams.map { $0.teamId == t.teamId ? t : $0 }
    }

    func team(forRoot uid: String) -> RelayTeam? { teams.first { $0.rootUid == uid && !uid.isEmpty } }

    /// Mitglieder eines Teams, Besitzer zuerst.
    func members(of teamId: String) -> [RelayMember] {
        guard let s = d.string(forKey: "relayMembers_\(teamId)"), let data = s.data(using: .utf8),
              let list = try? JSONDecoder().decode([RelayMember].self, from: data) else { return [] }
        return list.sorted { ($0.isOwner ? 0 : 1, $0.name.lowercased()) < ($1.isOwner ? 0 : 1, $1.name.lowercased()) }
    }

    private func setMembers(_ teamId: String, _ list: [RelayMember]) {
        if let data = try? JSONEncoder().encode(list), let s = String(data: data, encoding: .utf8) { d.set(s, forKey: "relayMembers_\(teamId)") }
        notifyChanged()
    }

    private func page(_ uid: String) -> Page? {
        try? container.mainContext.fetch(FetchDescriptor<Page>(predicate: #Predicate { $0.uid == uid })).first
    }

    /// Gehört die Seite (oder einer ihrer Vorfahren) zu einem Vermittler-Team?
    func team(containing uid: String) -> RelayTeam? {
        teamOf(uid, teams: teams, parent: { self.page($0)?.parentID })
    }

    private func teamOf(_ uid: String, teams: [RelayTeam], parent: (String) -> String?) -> RelayTeam? {
        guard !teams.isEmpty else { return nil }
        var byRoot: [String: RelayTeam] = [:]
        for t in teams where !t.rootUid.isEmpty && byRoot[t.rootUid] == nil { byRoot[t.rootUid] = t }
        var cur: String? = uid
        var steps = 0
        while let c = cur, steps < 50 {
            steps += 1
            if let t = byRoot[c] { return t }
            cur = parent(c)
        }
        return nil
    }

    /// Alle Seiten mit Elternverweis – für viele Abfragen auf einmal.
    private func parentMap() -> [String: String] {
        let all = (try? container.mainContext.fetch(FetchDescriptor<Page>())) ?? []
        var m: [String: String] = [:]
        for p in all { if let pid = p.parentID { m[p.uid] = pid } }
        return m
    }

    private func teamPages(_ teamId: String) -> [Page] {
        let all = (try? container.mainContext.fetch(FetchDescriptor<Page>())) ?? []
        var parents: [String: String] = [:]
        for p in all { if let pid = p.parentID { parents[p.uid] = pid } }
        let list = teams
        return all.filter { p in teamOf(p.uid, teams: list, parent: { uid in parents[uid] })?.teamId == teamId }
    }

    private func handleLocalSave(_ note: Notification) {
        guard !applyingRemote, !teams.isEmpty else { return }
        var ids: [PersistentIdentifier] = []
        for k in [ModelContext.NotificationKey.insertedIdentifiers, .updatedIdentifiers] {
            ids += (note.userInfo?[k.rawValue] as? [PersistentIdentifier]) ?? []
        }
        guard !ids.isEmpty else { return }
        let ctx = container.mainContext
        let uids = ids.compactMap { (ctx.model(for: $0) as? Page)?.uid }.filter { team(containing: $0) != nil }
        if !uids.isEmpty { relayDirty.formUnion(uids) }
    }

    /// Aufruf aus PageStore.deleteForever (vor dem Löschen, die Seite existiert noch).
    func deleted(_ p: Page) {
        guard !suppressDeletes, !applyingRemote, let t = team(containing: p.uid) else { return }
        relayDeleted.insert("\(t.teamId)|\(p.uid)")
        relayDirty.remove(p.uid)
    }

    /// Nach „In Team verschieben“: die Seite und alle Unterseiten an den Vermittler senden.
    func markSubtreeDirty(_ p: Page) {
        var uids: [String] = []
        func walk(_ x: Page) {
            uids.append(x.uid)
            PageStore.children(of: x, in: container.mainContext).forEach(walk)
        }
        walk(p)
        relayDirty.formUnion(uids)
    }

    /// Verschiebt eine eigene Seite in ein Vermittler-Team.
    func moveIntoTeam(_ page: Page, team root: Page) {
        guard team(forRoot: root.uid) != nil, page.uid != root.uid else { return }
        page.parentID = root.uid
        page.spaceRaw = Space.personal.rawValue
        try? container.mainContext.save()
        markSubtreeDirty(page)
        Task { await syncNow() }
    }

    private var myName: String {
        if let n = d.string(forKey: "displayName")?.trimmingCharacters(in: .whitespaces), !n.isEmpty { return n }
        #if os(iOS)
        return UIDevice.current.name
        #else
        return Host.current().localizedName ?? "Mac"
        #endif
    }

    private var myPlatform: String {
        #if os(iOS)
        return "ios"
        #else
        return "macos"
        #endif
    }

    // MARK: Vermittler-Schnittstelle

    private struct Change {
        let recordId: String
        let seq: Int64
        let data: String?
        let deleted: Bool
    }

    @discardableResult
    private func call(_ method: String, _ path: String, auth: String?, body: [String: Any]? = nil) async throws -> [String: Any] {
        guard let url = URL(string: Self.baseURL + path) else { throw RelayError.http(0) }
        var req = URLRequest(url: url, timeoutInterval: 60)
        req.httpMethod = method
        if let auth { req.setValue("Bearer \(auth)", forHTTPHeaderField: "Authorization") }
        if body != nil || method == "POST" || method == "PUT" {
            req.httpBody = try JSONSerialization.data(withJSONObject: body ?? [String: Any]())
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        let (data, resp) = try await URLSession.shared.data(for: req)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else { throw RelayError.http(code) }
        return ((try? JSONSerialization.jsonObject(with: data)) as? [String: Any]) ?? [:]
    }

    private func recordPath(_ teamId: String, _ recordId: String) -> String {
        "/v1/teams/\(teamId)/records/\(RelayLink.encode(recordId))"
    }

    private func authOf(_ t: RelayTeam) throws -> String { try RelayCrypto.auth(key: t.key, teamId: t.teamId) }

    private func put(_ t: RelayTeam, _ recordId: String, plain: Data) async throws {
        let data = try RelayCrypto.encrypt(key: t.key, plain: plain)
        try await call("PUT", recordPath(t.teamId, recordId), auth: try authOf(t), body: ["data": data])
    }

    private func changes(_ t: RelayTeam, since: Int64) async throws -> ([Change], Int64) {
        let j = try await call("GET", "/v1/teams/\(t.teamId)/changes?since=\(since)&limit=500", auth: try authOf(t))
        let list: [Change] = ((j["changes"] as? [[String: Any]]) ?? []).compactMap { o in
            guard let rid = o["recordId"] as? String, let seq = (o["seq"] as? NSNumber)?.int64Value else { return nil }
            return Change(recordId: rid, seq: seq, data: o["data"] as? String, deleted: (o["deleted"] as? NSNumber)?.boolValue ?? false)
        }
        let latest = (j["latest"] as? NSNumber)?.int64Value ?? list.map(\.seq).max() ?? since
        return (list, latest)
    }

    private func putMember(_ t: RelayTeam) async throws {
        let m = RelayMember(id: t.memberId, name: myName, platform: myPlatform, storage: StorageKind.current.rawValue,
                            joinedAt: Date().relayMillis, role: t.owner ? "owner" : "member")
        try await put(t, "m:\(t.memberId)", plain: try JSONEncoder().encode(m))
        var list = members(of: t.teamId).filter { $0.id != m.id }
        list.append(m)
        setMembers(t.teamId, list)
    }

    private func putPage(_ t: RelayTeam, _ p: Page) async throws {
        try await put(t, "p:\(p.uid)", plain: try JSONEncoder().encode(DriveRecord(p)))
    }

    // MARK: Sperre (eine Aktion nach der anderen, wie der Mutex der Android-App)

    private func lock() async {
        while busy { try? await Task.sleep(for: .milliseconds(100)) }
        busy = true
    }

    private func unlock() { busy = false }

    // MARK: Abgleich

    /// Fremde Änderungen holen, eigene Team-Seiten und Löschungen senden.
    func syncNow() async {
        guard !busy, !teams.isEmpty else { return }
        busy = true
        defer { busy = false }
        do {
            for t0 in teams {
                try await pull(t0)
                guard let t = teams.first(where: { $0.teamId == t0.teamId }) else { continue }
                let parents = parentMap()
                let list = teams
                let mine = relayDirty.filter { uid in teamOf(uid, teams: list, parent: { parents[$0] })?.teamId == t.teamId }
                for uid in mine {
                    guard let p = page(uid) else { relayDirty.remove(uid); continue }
                    let stamp = p.updatedAt
                    try await putPage(t, p)
                    // Während des Sendens erneut geändert? Dann beim nächsten Mal noch einmal senden.
                    if page(uid)?.updatedAt == stamp { relayDirty.remove(uid) }
                }
                let auth = try authOf(t)
                for key in relayDeleted where key.hasPrefix(t.teamId + "|") {
                    let uid = String(key.dropFirst(t.teamId.count + 1))
                    _ = try? await call("DELETE", recordPath(t.teamId, "p:" + uid), auth: auth)
                    relayDeleted.remove(key)
                }
            }
            // Vermerke für Seiten, die zu keinem Team (mehr) gehören, verwerfen.
            let parents = parentMap()
            let list = teams
            relayDirty = relayDirty.filter { uid in teamOf(uid, teams: list, parent: { parents[$0] }) != nil }
            let ids = Set(list.map(\.teamId))
            relayDeleted = relayDeleted.filter { ids.contains(String($0.split(separator: "|").first ?? "")) }
            lastError = nil
        } catch {
            log.error("Team-Abgleich: \(error.localizedDescription)")
            lastError = error.localizedDescription
        }
        notifyChanged()
    }

    private func pull(_ t0: RelayTeam) async throws {
        var t = t0
        var since = t.since
        var members: [String: RelayMember] = [:]
        for m in self.members(of: t.teamId) { members[m.id] = m }
        while true {
            let (list, latest) = try await changes(t, since: since)
            if list.isEmpty { break }
            // Erst entschlüsseln, damit die oberste Team-Seite bekannt ist, bevor Unterseiten geprüft werden.
            var records: [(Change, DriveRecord?)] = []
            for c in list {
                if c.recordId.hasPrefix("m:") {
                    let id = String(c.recordId.dropFirst(2))
                    if c.deleted {
                        members[id] = nil
                    } else if let data = c.data, let plain = RelayCrypto.decrypt(key: t.key, data: data),
                              let m = try? JSONDecoder().decode(RelayMember.self, from: plain) {
                        members[id] = m
                    }
                    continue
                }
                guard c.recordId.hasPrefix("p:") else { continue }
                var rec: DriveRecord?
                if !c.deleted, let data = c.data, let plain = RelayCrypto.decrypt(key: t.key, data: data) {
                    rec = try? JSONDecoder().decode(DriveRecord.self, from: plain)
                    if let r = rec, t.rootUid.isEmpty, (r.parentID ?? "").isEmpty, r.space == Page.teamSpace {
                        t.rootUid = r.uid
                        update(t)
                    }
                }
                records.append((c, rec))
            }
            for (c, rec) in records {
                let uid = String(c.recordId.dropFirst(2))
                if c.deleted {
                    if !relayDirty.contains(uid) { removeLocal(uid, team: t) }
                } else if let rec, rec.uid == uid {
                    apply(rec, team: t)
                }
            }
            since = latest
            if list.count < 500 { break }
        }
        setMembers(t.teamId, Array(members.values))
        if since != t0.since || t != t0 {
            t.since = since
            update(t)
        }
    }

    /// Fremden Stand übernehmen: neuerer `updatedAt` gewinnt (Gleichstand: der Vermittler gewinnt, wie in der Android-App).
    private func apply(_ r: DriveRecord, team t: RelayTeam) {
        let ctx = container.mainContext
        let local = page(r.uid)
        if let local {
            // Nur Seiten dieses Teams überschreiben – nie eigene Seiten außerhalb des Teams mit gleicher Kennung.
            guard team(containing: r.uid)?.teamId == t.teamId else { return }
            if local.updatedAt.relayMillis > r.updatedAt { return }
        }
        applyingRemote = true
        defer { applyingRemote = false }
        let p = local ?? {
            let n = Page(title: r.title ?? "", icon: r.icon ?? "📄", kind: PageKind(rawValue: r.kind ?? "") ?? .document, parentID: r.parentID, space: .personal)
            n.uid = r.uid
            ctx.insert(n)
            return n
        }()
        r.write(into: p)
        try? ctx.save()   // CloudSync/DriveSync übernehmen die Seite in den eigenen Speicher
        relayDirty.remove(r.uid)
    }

    private func removeLocal(_ uid: String, team t: RelayTeam) {
        guard let p = page(uid), team(containing: uid)?.teamId == t.teamId else { return }
        applyingRemote = true
        defer { applyingRemote = false }
        // Auch aus dem eigenen Speicher entfernen, sonst käme die Seite von dort zurück.
        CloudSync.shared?.deleted(p)
        DriveSync.shared?.deleted(p)
        container.mainContext.delete(p)
        try? container.mainContext.save()
    }

    // MARK: Aktionen

    /// Neues Team: oberste Seite anlegen, beim Vermittler anmelden, sich selbst als Besitzer eintragen.
    func createTeam(name: String) async throws -> Page {
        await lock()
        defer { unlock() }
        let ctx = container.mainContext
        let root = Page(title: name, icon: "👥")
        root.spaceRaw = Page.teamSpace
        root.blocks = [Block()]
        let t = RelayTeam(teamId: RelayCrypto.randomId(16), key: RelayCrypto.newKey(), name: name, rootUid: root.uid, owner: true)
        let auth = try authOf(t)
        try await call("POST", "/v1/teams", auth: nil, body: ["teamId": t.teamId, "authHash": RelayCrypto.authHash(auth)])
        teams = teams + [t]
        ctx.insert(root)
        try? ctx.save()
        try await putMember(t)
        try await putPage(t, root)
        relayDirty.remove(root.uid)
        return root
    }

    /// Einladung annehmen: Seiten holen, sich als Mitglied eintragen. Liefert die uid der Team-Seite (leer, falls noch keine da ist).
    func join(link: String) async throws -> String {
        guard let parsed = RelayLink.parse(link) else { throw RelayError.invalidLink }
        await lock()
        defer { unlock() }
        if let existing = teams.first(where: { $0.teamId == parsed.teamId }) { return existing.rootUid }
        _ = try RelayCrypto.auth(key: parsed.key, teamId: parsed.teamId)   // Schlüssel prüfen
        let t0 = RelayTeam(teamId: parsed.teamId, key: parsed.key, name: parsed.name, rootUid: "")
        teams = teams + [t0]
        do {
            try await pull(t0)
            guard let t = teams.first(where: { $0.teamId == parsed.teamId }) else { throw RelayError.unknownTeam }
            try await putMember(t)
            return t.rootUid
        } catch {
            // Falscher oder ungültiger Link: kein halbes Team zurücklassen.
            teams = teams.filter { $0.teamId != parsed.teamId }
            d.removeObject(forKey: "relayMembers_\(parsed.teamId)")
            throw error
        }
    }

    /// Mitglied entfernen: neuer Schlüssel, alles neu verschlüsselt. Liefert den neuen Einladungslink für die übrigen Mitglieder.
    func removeMember(teamId: String, memberId: String) async throws -> String {
        await lock()
        defer { unlock() }
        guard let t = teams.first(where: { $0.teamId == teamId }) else { throw RelayError.unknownTeam }
        let oldAuth = try authOf(t)
        try await call("DELETE", recordPath(t.teamId, "m:\(memberId)"), auth: oldAuth)
        var nt = t
        nt.key = RelayCrypto.newKey()
        let newAuth = try authOf(nt)
        try await call("POST", "/v1/teams/\(t.teamId)/rotate", auth: oldAuth, body: ["authHash": RelayCrypto.authHash(newAuth)])
        update(nt)
        for p in teamPages(teamId) { try await putPage(nt, p) }
        let others = members(of: teamId).filter { $0.id != memberId }
        for m in others { try await put(nt, "m:\(m.id)", plain: try JSONEncoder().encode(m)) }
        setMembers(teamId, others)
        return nt.inviteLink
    }

    /// Team auflösen (Besitzer): Daten beim Vermittler löschen; die Seiten bleiben bei dir.
    func dissolve(teamId: String) async throws {
        await lock()
        defer { unlock() }
        guard let t = teams.first(where: { $0.teamId == teamId }) else { throw RelayError.unknownTeam }
        _ = try? await call("DELETE", "/v1/teams/\(t.teamId)", auth: try authOf(t))
        teams = teams.filter { $0.teamId != teamId }
        d.removeObject(forKey: "relayMembers_\(teamId)")
    }

    /// Team verlassen (Mitglied): Eintrag entfernen, Team-Seiten von diesem Gerät und aus dem eigenen Speicher löschen.
    func leave(teamId: String) async throws {
        await lock()
        guard let t = teams.first(where: { $0.teamId == teamId }) else { unlock(); throw RelayError.unknownTeam }
        if let auth = try? authOf(t) { _ = try? await call("DELETE", recordPath(t.teamId, "m:\(t.memberId)"), auth: auth) }
        teams = teams.filter { $0.teamId != teamId }
        d.removeObject(forKey: "relayMembers_\(teamId)")
        unlock()
        if !t.rootUid.isEmpty, let root = page(t.rootUid) {
            suppressDeletes = true
            PageStore.deleteForever(root, in: container.mainContext)
            suppressDeletes = false
        }
    }
}

private extension Date {
    var relayMillis: Int64 { Int64((timeIntervalSince1970 * 1000).rounded()) }
}
