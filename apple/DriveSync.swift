import Foundation
import SwiftData
import AuthenticationServices
import CryptoKit
import Security
import os
#if os(iOS)
import UIKit
#else
import AppKit
#endif

/// Gewählter Speicherort; der Wert wird gespeichert (UserDefaults „storage“) und nie übersetzt.
enum StorageKind: String {
    case icloud, gdrive
    static var current: StorageKind { StorageKind(rawValue: UserDefaults.standard.string(forKey: "storage") ?? "") ?? .icloud }
}

// MARK: - Google-Anmeldung (OAuth 2.0 mit PKCE, Scope drive.file)

/// Anmeldung bei Google für den Speicherort Google Drive. Kein Client-Geheimnis; Tokens nur im Schlüsselbund dieses Geräts.
/// Kennung: iOS/macOS-Client im Google-Cloud-Projekt (siehe docs/MULTICLOUD.md).
@MainActor
final class GoogleAuth: NSObject, ASWebAuthenticationPresentationContextProviding {
    static let shared = GoogleAuth()

    static let clientID = "676840351597-4o7d5ldhtli2e956gfuo2p0p23mllp1j.apps.googleusercontent.com"
    static let scheme = "com.googleusercontent.apps.676840351597-4o7d5ldhtli2e956gfuo2p0p23mllp1j"
    static let redirect = scheme + ":/oauth2redirect"
    static let scopes = "https://www.googleapis.com/auth/drive.file openid email"

    struct AuthRequired: LocalizedError {
        var errorDescription: String? { String(localized: "Bitte erneut mit Google anmelden.", comment: "Google-Drive-Anmeldung abgelaufen") }
    }

    private var session: ASWebAuthenticationSession?
    private var accessToken: String?
    private var expires = Date.distantPast

    var isSignedIn: Bool { GoogleKeychain.read("refresh") != nil }
    var email: String? { UserDefaults.standard.string(forKey: "googleEmail") }

    nonisolated func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        MainActor.assumeIsolated {
            #if os(iOS)
            let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
            return scenes.flatMap(\.windows).first(where: \.isKeyWindow) ?? ASPresentationAnchor()
            #else
            return NSApplication.shared.keyWindow ?? NSApplication.shared.windows.first ?? ASPresentationAnchor()
            #endif
        }
    }

    /// Anmeldung im Browserfenster des Systems; danach liegen die Tokens im Schlüsselbund.
    func signIn() async throws {
        let verifier = Self.random(64)
        let state = Self.random(24)
        let challenge = Data(SHA256.hash(data: Data(verifier.utf8))).base64URL
        var c = URLComponents(string: "https://accounts.google.com/o/oauth2/v2/auth")!
        c.queryItems = [
            .init(name: "client_id", value: Self.clientID), .init(name: "redirect_uri", value: Self.redirect),
            .init(name: "response_type", value: "code"), .init(name: "scope", value: Self.scopes),
            .init(name: "code_challenge", value: challenge), .init(name: "code_challenge_method", value: "S256"),
            .init(name: "state", value: state), .init(name: "prompt", value: "consent"),
        ]
        let callback: URL = try await withCheckedThrowingContinuation { cont in
            let s = ASWebAuthenticationSession(url: c.url!, callbackURLScheme: Self.scheme) { url, error in
                if let url { cont.resume(returning: url) } else { cont.resume(throwing: error ?? AuthRequired()) }
            }
            s.presentationContextProvider = self
            s.prefersEphemeralWebBrowserSession = false
            session = s
            s.start()
        }
        session = nil
        let items = URLComponents(url: callback, resolvingAgainstBaseURL: false)?.queryItems ?? []
        guard items.first(where: { $0.name == "state" })?.value == state,
              let code = items.first(where: { $0.name == "code" })?.value else { throw AuthRequired() }
        let json = try await tokenRequest([
            "client_id": Self.clientID, "code": code, "grant_type": "authorization_code",
            "redirect_uri": Self.redirect, "code_verifier": verifier,
        ])
        guard let refresh = json["refresh_token"] as? String else { throw AuthRequired() }
        GoogleKeychain.write("refresh", refresh)
        remember(json)
        if let id = json["id_token"] as? String, let mail = Self.email(fromIDToken: id) {
            UserDefaults.standard.set(mail, forKey: "googleEmail")
        }
    }

    /// Gültiges Zugriffstoken, bei Bedarf mit dem Refresh-Token erneuert.
    func token() async throws -> String {
        if let accessToken, Date() < expires.addingTimeInterval(-60) { return accessToken }
        guard let refresh = GoogleKeychain.read("refresh") else { throw AuthRequired() }
        let json: [String: Any]
        do {
            json = try await tokenRequest(["client_id": Self.clientID, "grant_type": "refresh_token", "refresh_token": refresh])
        } catch let e as TokenError where e.code == "invalid_grant" {
            signOut(); throw AuthRequired()
        }
        remember(json)
        guard let t = accessToken else { throw AuthRequired() }
        return t
    }

    func signOut() {
        GoogleKeychain.delete("refresh")
        accessToken = nil
        UserDefaults.standard.removeObject(forKey: "googleEmail")
    }

    private func remember(_ json: [String: Any]) {
        accessToken = json["access_token"] as? String
        expires = Date().addingTimeInterval(TimeInterval((json["expires_in"] as? Int) ?? 3600))
    }

    struct TokenError: LocalizedError { let code: String; var errorDescription: String? { "Google: \(code)" } }

    private func tokenRequest(_ form: [String: String]) async throws -> [String: Any] {
        var req = URLRequest(url: URL(string: "https://oauth2.googleapis.com/token")!)
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var c = URLComponents(); c.queryItems = form.map { URLQueryItem(name: $0.key, value: $0.value) }
        req.httpBody = c.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B").data(using: .utf8)
        let (data, resp) = try await URLSession.shared.data(for: req)
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        guard (resp as? HTTPURLResponse)?.statusCode == 200 else { throw TokenError(code: json["error"] as? String ?? "HTTP") }
        return json
    }

    private static func random(_ n: Int) -> String {
        let chars = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~")
        return String((0..<n).map { _ in chars[Int.random(in: 0..<chars.count)] })
    }

    private static func email(fromIDToken t: String) -> String? {
        let parts = t.split(separator: ".")
        guard parts.count > 1 else { return nil }
        var s = String(parts[1]).replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s += "=" }
        guard let d = Data(base64Encoded: s), let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return nil }
        return o["email"] as? String
    }
}

private extension Data {
    var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}

/// Kleiner Schlüsselbund-Zugriff für die Google-Tokens (nur dieses Gerät, nicht über iCloud-Schlüsselbund geteilt).
enum GoogleKeychain {
    private static let service = "com.e472d4wgb2.ordo.google"
    static func write(_ key: String, _ value: String) {
        delete(key)
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: key,
                                kSecValueData as String: Data(value.utf8), kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        SecItemAdd(q as CFDictionary, nil)
    }
    static func read(_ key: String) -> String? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: key,
                                kSecReturnData as String: true, kSecMatchLimit as String: kSecMatchLimitOne]
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }
    static func delete(_ key: String) {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: key]
        SecItemDelete(q as CFDictionary)
    }
}

// MARK: - Abgleich mit Google Drive

/// Speicherort Google Drive: Ordner „Ordo“ im Drive der Person, je Seite eine Datei „<uid>.json“ im selben Format wie
/// die Android-App (docs/MULTICLOUD.md). Änderungen über die Drive-„changes“-Liste, Löschen = Drive-Papierkorb.
@MainActor
final class DriveSync {
    static var shared: DriveSync?   // stark gehalten: kann auch aus den Einstellungen entstehen

    private let container: ModelContainer
    private let status: SyncStatus
    private let log = Logger(subsystem: "com.e472d4wgb2.ordo", category: "drive")
    private var observer: NSObjectProtocol?
    private var applyingRemote = false
    private var running = false
    private let d = UserDefaults.standard

    init(container: ModelContainer, status: SyncStatus) {
        self.container = container
        self.status = status
        Self.shared = self
        observer = NotificationCenter.default.addObserver(forName: ModelContext.didSave, object: nil, queue: .main) { [weak self] note in
            MainActor.assumeIsolated { self?.handleLocalSave(note) }
        }
    }

    // Lokaler Stand: offene Uploads, Löschungen, Datei-IDs, Drive-Marke und Ordner.
    private var dirty: Set<String> {
        get { Set(d.stringArray(forKey: "driveDirty") ?? []) }
        set { d.set(Array(newValue), forKey: "driveDirty") }
    }
    private var pendingDeletes: Set<String> {
        get { Set(d.stringArray(forKey: "driveDeleted") ?? []) }
        set { d.set(Array(newValue), forKey: "driveDeleted") }
    }
    private var fileIDs: [String: String] {
        get { d.dictionary(forKey: "driveFileIDs") as? [String: String] ?? [:] }
        set { d.set(newValue, forKey: "driveFileIDs") }
    }
    private var pageToken: String? {
        get { d.string(forKey: "drivePageToken") }
        set { d.set(newValue, forKey: "drivePageToken") }
    }
    private var folderID: String? {
        get { d.string(forKey: "driveFolderID") }
        set { d.set(newValue, forKey: "driveFolderID") }
    }

    /// Umzug nach Google Drive: alle eigenen Seiten hochladen, Marken neu beginnen; Seiten anderer (iCloud-Freigaben)
    /// bleiben dort und werden hier entfernt.
    static func prepareMove(container: ModelContainer) {
        let ctx = container.mainContext
        let all = (try? ctx.fetch(FetchDescriptor<Page>())) ?? []
        for p in all where p.isSharedWithMe { ctx.delete(p) }
        let own = all.filter { !$0.isSharedWithMe }
        for p in own where p.zoneName != "Ordo" { p.zoneName = "Ordo"; p.shareURL = nil; p.ckSystemFields = nil }
        try? ctx.save()
        let d = UserDefaults.standard
        d.set(own.map(\.uid), forKey: "driveDirty")
        for k in ["driveDeleted", "driveFileIDs", "drivePageToken", "driveFolderID"] { d.removeObject(forKey: k) }
        d.set(StorageKind.gdrive.rawValue, forKey: "storage")
    }

    private func handleLocalSave(_ note: Notification) {
        guard !applyingRemote else { return }
        var ids: [PersistentIdentifier] = []
        for k in [ModelContext.NotificationKey.insertedIdentifiers, .updatedIdentifiers] {
            ids += (note.userInfo?[k.rawValue] as? [PersistentIdentifier]) ?? []
        }
        let ctx = container.mainContext
        let uids = ids.compactMap { (ctx.model(for: $0) as? Page)?.uid }
        if !uids.isEmpty { dirty.formUnion(uids) }
    }

    func deleted(_ p: Page) {
        pendingDeletes.insert(p.uid)
        dirty.remove(p.uid)
    }

    func syncNow() async {
        guard !running, StorageKind.current == .gdrive, GoogleAuth.shared.isSignedIn else { return }
        running = true
        defer { running = false }
        do {
            try await pull()
            try await push()
            status.lastSync = Date(); status.lastError = nil
        } catch {
            log.error("Drive-Abgleich: \(error.localizedDescription)")
            status.lastError = error.localizedDescription
        }
    }

    // MARK: Drive-Schnittstelle

    private struct NotFound: Error {}
    private struct DriveError: LocalizedError { let text: String; var errorDescription: String? { text } }
    private let api = "https://www.googleapis.com/drive/v3"
    private let uploadAPI = "https://www.googleapis.com/upload/drive/v3"

    private func send(_ url: String, method: String = "GET", body: Data? = nil, contentType: String = "application/json") async throws -> [String: Any] {
        let data = try await raw(url, method: method, body: body, contentType: contentType)
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
    }

    private func raw(_ url: String, method: String = "GET", body: Data? = nil, contentType: String = "application/json") async throws -> Data {
        var req = URLRequest(url: URL(string: url)!)
        req.httpMethod = method
        req.setValue("Bearer \(try await GoogleAuth.shared.token())", forHTTPHeaderField: "Authorization")
        if let body { req.httpBody = body; req.setValue(contentType, forHTTPHeaderField: "Content-Type") }
        let (data, resp) = try await URLSession.shared.data(for: req)
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        if code == 401 { throw GoogleAuth.AuthRequired() }
        if code == 404 { throw NotFound() }
        guard (200..<300).contains(code) else {
            let msg = ((try? JSONSerialization.jsonObject(with: data)) as? [String: Any]).flatMap { ($0["error"] as? [String: Any])?["message"] as? String }
            throw DriveError(text: msg ?? "Google Drive: HTTP \(code)")
        }
        return data
    }

    private func q(_ s: String) -> String { s.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? s }

    private func ensureFolder() async throws -> String {
        if let id = folderID, let f = try? await send("\(api)/files/\(id)?fields=id,trashed"), (f["trashed"] as? Bool) != true { return id }
        let query = "name = 'Ordo' and mimeType = 'application/vnd.google-apps.folder' and trashed = false and 'root' in parents"
        let found = try await send("\(api)/files?q=\(q(query))&fields=files(id)&spaces=drive")
        let id: String
        if let existing = (found["files"] as? [[String: Any]])?.first?["id"] as? String {
            id = existing
        } else {
            let body = try JSONSerialization.data(withJSONObject: ["name": "Ordo", "mimeType": "application/vnd.google-apps.folder"])
            id = try await send("\(api)/files?fields=id", method: "POST", body: body)["id"] as? String ?? ""
        }
        if id != folderID { fileIDs = [:] }
        folderID = id
        return id
    }

    // MARK: Holen

    private func pull() async throws {
        let folder = try await ensureFolder()
        var ids = fileIDs
        if pageToken == nil {
            let start = try await send("\(api)/changes/startPageToken")["startPageToken"] as? String
            var next: String?
            repeat {
                var url = "\(api)/files?q=\(q("'\(folder)' in parents and trashed = false"))&fields=nextPageToken,files(id,name)&pageSize=200"
                if let next { url += "&pageToken=\(q(next))" }
                let list = try await send(url)
                for f in (list["files"] as? [[String: Any]]) ?? [] {
                    guard let id = f["id"] as? String, (f["name"] as? String)?.hasSuffix(".json") == true else { continue }
                    if let rec = try? await record(id) { apply(rec); ids[rec.uid] = id }
                }
                next = list["nextPageToken"] as? String
            } while next != nil
            fileIDs = ids
            pageToken = start
            return
        }
        var more = true
        while more, let token = pageToken {
            let json = try await send("\(api)/changes?pageToken=\(q(token))&fields=nextPageToken,newStartPageToken,changes(fileId,removed,file(id,name,parents,trashed))&pageSize=200&spaces=drive")
            let byFile = Dictionary(uniqueKeysWithValues: ids.map { ($0.value, $0.key) })
            for c in (json["changes"] as? [[String: Any]]) ?? [] {
                guard let fid = c["fileId"] as? String else { continue }
                let file = c["file"] as? [String: Any]
                if (c["removed"] as? Bool) == true || (file?["trashed"] as? Bool) == true {
                    if let uid = byFile[fid] { removeLocal(uid); ids[uid] = nil }
                    continue
                }
                guard (file?["parents"] as? [String])?.contains(folder) == true, (file?["name"] as? String)?.hasSuffix(".json") == true else { continue }
                if let rec = try? await record(fid) { apply(rec); ids[rec.uid] = fid }
            }
            fileIDs = ids
            let next = json["nextPageToken"] as? String
            pageToken = next ?? (json["newStartPageToken"] as? String) ?? token
            more = next != nil
        }
    }

    private func record(_ fileID: String) async throws -> DriveRecord {
        try JSONDecoder().decode(DriveRecord.self, from: try await raw("\(api)/files/\(fileID)?alt=media"))
    }

    private func page(_ uid: String) -> Page? {
        try? container.mainContext.fetch(FetchDescriptor<Page>(predicate: #Predicate { $0.uid == uid })).first
    }

    private func apply(_ r: DriveRecord) {
        let ctx = container.mainContext
        let local = page(r.uid)
        if let local, dirty.contains(r.uid), local.updatedAt.millis > r.updatedAt { return }   // eigene neuere Änderung gewinnt
        applyingRemote = true
        defer { applyingRemote = false }
        let p = local ?? {
            let n = Page(title: r.title ?? "", icon: r.icon ?? "📄", kind: PageKind(rawValue: r.kind ?? "") ?? .document, parentID: r.parentID, space: .personal)
            n.uid = r.uid
            ctx.insert(n)
            return n
        }()
        r.write(into: p)
        try? ctx.save()
        dirty.remove(r.uid)
    }

    private func removeLocal(_ uid: String) {
        guard let p = page(uid), !dirty.contains(uid) else { return }
        applyingRemote = true
        container.mainContext.delete(p)
        try? container.mainContext.save()
        applyingRemote = false
    }

    // MARK: Hochladen

    private func push() async throws {
        let folder = try await ensureFolder()
        var ids = fileIDs
        for uid in dirty {
            guard let p = page(uid), !p.isSharedWithMe else { dirty.remove(uid); continue }
            let body = try JSONEncoder().encode(DriveRecord(p))
            var done = false
            if let fid = ids[uid] {
                do { _ = try await raw("\(uploadAPI)/files/\(fid)?uploadType=media", method: "PATCH", body: body); done = true } catch is NotFound { ids[uid] = nil }
            }
            if !done {
                let boundary = "ordo-\(UUID().uuidString)"
                let meta = try JSONSerialization.data(withJSONObject: ["name": "\(uid).json", "mimeType": "application/json", "parents": [folder]])
                var m = Data()
                m.append("--\(boundary)\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n".data(using: .utf8)!)
                m.append(meta)
                m.append("\r\n--\(boundary)\r\nContent-Type: application/json\r\n\r\n".data(using: .utf8)!)
                m.append(body)
                m.append("\r\n--\(boundary)--".data(using: .utf8)!)
                let created = try await send("\(uploadAPI)/files?uploadType=multipart&fields=id", method: "POST", body: m, contentType: "multipart/related; boundary=\(boundary)")
                if let id = created["id"] as? String { ids[uid] = id }
            }
            fileIDs = ids
            dirty.remove(uid)
        }
        for uid in pendingDeletes {
            if let fid = ids[uid] {
                let body = try JSONSerialization.data(withJSONObject: ["trashed": true])
                _ = try? await raw("\(api)/files/\(fid)", method: "PATCH", body: body)
                ids[uid] = nil
            }
            pendingDeletes.remove(uid)
        }
        fileIDs = ids
    }
}

/// Eine Seite im Dateiformat der Speicherorte (gleich wie `Page` der Android-App, Zeiten in Millisekunden).
struct DriveRecord: Codable {
    var uid: String
    var title: String?
    var icon: String?
    var kind: String?
    var parentID: String?
    var space: String?
    var sortIndex: Double?
    var isFavorite: Bool?
    var isLocked: Bool?
    var isFullWidth: Bool?
    var coverIndex: Int?
    var createdAt: Int64?
    var updatedAt: Int64
    var trashedAt: Int64?
    var content: String?
    var zoneName: String?
    var zoneOwner: String?

    @MainActor init(_ p: Page) {
        uid = p.uid; title = p.title; icon = p.icon; kind = p.kindRaw; parentID = p.parentID; space = p.spaceRaw
        sortIndex = p.sortIndex; isFavorite = p.isFavorite; isLocked = p.isLocked; isFullWidth = p.isFullWidth
        coverIndex = p.coverIndex; createdAt = p.createdAt.millis; updatedAt = p.updatedAt.millis; trashedAt = p.trashedAt?.millis
        content = SyncContent.encode(p); zoneName = "Ordo"; zoneOwner = ""
    }

    @MainActor func write(into p: Page) {
        p.title = title ?? ""; p.icon = icon ?? "📄"; p.kindRaw = kind ?? PageKind.document.rawValue
        p.parentID = (parentID?.isEmpty ?? true) ? nil : parentID
        p.spaceRaw = space ?? Space.personal.rawValue
        p.sortIndex = sortIndex ?? 0; p.isFavorite = isFavorite ?? false; p.isLocked = isLocked ?? false
        p.isFullWidth = isFullWidth ?? false; p.coverIndex = coverIndex ?? -1
        if let createdAt { p.createdAt = Date(millis: createdAt) }
        p.updatedAt = Date(millis: updatedAt)
        p.trashedAt = trashedAt.map { Date(millis: $0) }
        p.zoneName = "Ordo"; p.zoneOwner = "__defaultOwner__"
        if let content { SyncContent.decode(content, into: p) }
    }
}

private extension Date {
    var millis: Int64 { Int64((timeIntervalSince1970 * 1000).rounded()) }
    init(millis: Int64) { self.init(timeIntervalSince1970: TimeInterval(millis) / 1000) }
}
