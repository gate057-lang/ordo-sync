import Foundation
import CloudKit
import SwiftData
import os

/// Synchronisiert Seiten über zwei CKSyncEngines:
/// - private Datenbank: eigener Bereich „Ordo“ und eigene geteilte Projekte („share-<uid>“)
/// - geteilte Datenbank: Projekte, zu denen man eingeladen wurde
/// Datenformat siehe docs/SYNC.md.
final class CloudSync: CKSyncEngineDelegate, @unchecked Sendable {
    static let defaultZone = "Ordo"
    static let recordType = "Page"
    @MainActor static weak var shared: CloudSync?

    private let container: ModelContainer
    private let status: SyncStatus
    let ckContainer: CKContainer
    private var privateEngine: CKSyncEngine?
    private var sharedEngine: CKSyncEngine?
    private let log = Logger(subsystem: "com.e472d4wgb2.ordo", category: "sync")
    @MainActor private var applyingRemote = false
    private var saveObserver: NSObjectProtocol?

    private static func stateURL(_ name: String) -> URL {
        let dir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir.appendingPathComponent(name)
    }
    /// Je iCloud-Umgebung eigene Sync-Stände: Entwicklung behält die bisherigen Dateinamen.
    private static var envSuffix: String { AppConfig.cloudEnvironment == "production" ? "-production" : "" }
    private static var privateStateFile: String { "ordo-sync-state\(envSuffix).json" }
    private static var sharedStateFile: String { "ordo-sync-shared\(envSuffix).json" }

    /// Wechsel zwischen Entwicklungs- und Produktionsumgebung (z. B. vom Entwicklungs-Build auf TestFlight/App Store):
    /// Die Inhalte bleiben auf dem Gerät und werden in die neue Umgebung hochgeladen. Die gemerkten Sync-Stände der
    /// neuen Umgebung passen nicht mehr zu den lokalen Daten und werden verworfen, damit beide Engines alles neu holen.
    /// Fremde Projekte werden lokal entfernt; ist man in der neuen Umgebung eingeladen, kommen sie von dort wieder.
    /// Eigene geteilte Projekte bleiben in ihrem Bereich: Gibt es ihn in der neuen Umgebung, bleibt die Freigabe
    /// erhalten, sonst holt `handleSent` (zoneNotFound) sie in den eigenen Bereich zurück.
    ///
    /// Ohne gemerkte Umgebung (erster Start mit dieser Prüfung) wird nichts umgebaut: Bis zum 29.11.2026 schrieben
    /// Entwicklungs- und TestFlight-Builds dieselbe Stand-Datei, ihre Umgebung lässt sich daran nicht erkennen.
    @MainActor
    private static func prepareEnvironment(container: ModelContainer) {
        let key = "ordoSyncEnvironment"
        let env = AppConfig.cloudEnvironment
        let last = UserDefaults.standard.string(forKey: key)
        UserDefaults.standard.set(env, forKey: key)
        guard let last, last != env else { return }
        for f in [privateStateFile, sharedStateFile] { try? FileManager.default.removeItem(at: stateURL(f)) }
        let ctx = container.mainContext
        for p in (try? ctx.fetch(FetchDescriptor<Page>())) ?? [] {
            if p.isSharedWithMe { ctx.delete(p); continue }
            p.ckSystemFields = nil
        }
        try? ctx.save()
    }

    @MainActor
    init(container: ModelContainer, status: SyncStatus) {
        self.container = container
        self.status = status
        self.ckContainer = CKContainer(identifier: AppConfig.containerID)
        Self.prepareEnvironment(container: container)

        func load(_ f: String) -> CKSyncEngine.State.Serialization? {
            (try? Data(contentsOf: Self.stateURL(f))).flatMap { try? JSONDecoder().decode(CKSyncEngine.State.Serialization.self, from: $0) }
        }
        let savedPrivate = load(Self.privateStateFile)
        var pc = CKSyncEngine.Configuration(database: ckContainer.privateCloudDatabase, stateSerialization: savedPrivate, delegate: self)
        pc.automaticallySync = true
        privateEngine = CKSyncEngine(pc)
        var sc = CKSyncEngine.Configuration(database: ckContainer.sharedCloudDatabase, stateSerialization: load(Self.sharedStateFile), delegate: self)
        sc.automaticallySync = true
        sharedEngine = CKSyncEngine(sc)
        Self.shared = self

        if savedPrivate == nil {
            privateEngine?.state.add(pendingDatabaseChanges: [.saveZone(CKRecordZone(zoneID: Self.zoneID(Self.defaultZone, CKCurrentUserDefaultName)))])
            enqueueAll()
        }

        saveObserver = NotificationCenter.default.addObserver(forName: ModelContext.didSave, object: nil, queue: .main) { [weak self] note in
            MainActor.assumeIsolated { self?.handleLocalSave(note) }
        }
    }

    static func zoneID(_ name: String, _ owner: String) -> CKRecordZone.ID {
        CKRecordZone.ID(zoneName: name, ownerName: owner)
    }

    private func recordID(_ p: Page) -> CKRecord.ID {
        CKRecord.ID(recordName: p.uid, zoneID: Self.zoneID(p.zoneName, p.zoneOwner))
    }

    private func engine(for p: Page) -> CKSyncEngine? {
        p.zoneOwner == CKCurrentUserDefaultName ? privateEngine : sharedEngine
    }

    private func isShared(_ engine: CKSyncEngine) -> Bool {
        engine.database.databaseScope == .shared
    }

    // MARK: Lokale Änderungen melden

    @MainActor
    private func handleLocalSave(_ note: Notification) {
        guard !applyingRemote else { return }
        var ids: [PersistentIdentifier] = []
        for k in [ModelContext.NotificationKey.insertedIdentifiers, .updatedIdentifiers] {
            ids += (note.userInfo?[k.rawValue] as? [PersistentIdentifier]) ?? []
        }
        let ctx = container.mainContext
        for p in ids.compactMap({ ctx.model(for: $0) as? Page }) {
            engine(for: p)?.state.add(pendingRecordZoneChanges: [.saveRecord(recordID(p))])
        }
    }

    @MainActor
    func deleted(_ p: Page) {
        engine(for: p)?.state.add(pendingRecordZoneChanges: [.deleteRecord(recordID(p))])
    }

    @MainActor
    func enqueueAll() {
        let pages = (try? container.mainContext.fetch(FetchDescriptor<Page>())) ?? []
        for p in pages { engine(for: p)?.state.add(pendingRecordZoneChanges: [.saveRecord(recordID(p))]) }
    }

    func syncNow() async {
        do {
            for e in [privateEngine, sharedEngine].compactMap({ $0 }) {
                try await e.fetchChanges()
                try await e.sendChanges()
            }
            await MainActor.run { status.lastSync = Date(); status.lastError = nil }
        } catch {
            await MainActor.run { status.lastError = error.localizedDescription }
        }
    }

    // MARK: Teilen

    enum ShareError: LocalizedError {
        case notOwner, noURL
        var errorDescription: String? {
            switch self {
            case .notOwner: String(localized: "Nur eigene Projekte können geteilt werden.")
            case .noURL: String(localized: "iCloud hat keine Freigabeadresse geliefert.")
            }
        }
    }

    /// Verschiebt ein Projekt (mit Unterseiten) in einen eigenen Bereich und gibt diesen frei. Liefert den Einladungslink.
    @MainActor
    func share(_ root: Page) async throws -> URL {
        guard !root.isSharedWithMe else { throw ShareError.notOwner }
        if let s = root.shareURL, let u = URL(string: s) { return InviteLink.make(shareURL: u, name: root.displayTitle) }
        let zoneName = "share-\(root.uid)"
        let zoneID = Self.zoneID(zoneName, CKCurrentUserDefaultName)
        let db = ckContainer.privateCloudDatabase
        _ = try await db.modifyRecordZones(saving: [CKRecordZone(zoneID: zoneID)], deleting: [])

        // Projekt und alle Unterseiten in den neuen Bereich umziehen.
        moveSubtree(root, toZone: zoneName)
        try await privateEngine?.sendChanges()

        let share = CKShare(recordZoneID: zoneID)
        share[CKShare.SystemFieldKey.title] = root.displayTitle as CKRecordValue
        share.publicPermission = .readWrite
        let result = try await db.modifyRecords(saving: [share], deleting: [])
        guard let saved = try result.saveResults[share.recordID]?.get() as? CKShare, let url = saved.url else { throw ShareError.noURL }
        root.shareURL = url.absoluteString
        try? container.mainContext.save()
        return InviteLink.make(shareURL: url, name: root.displayTitle)
    }

    /// Zieht eine Seite samt Unterseiten in einen anderen eigenen Bereich um (alte Datensätze löschen, neue anlegen).
    @MainActor
    private func moveSubtree(_ root: Page, toZone zoneName: String) {
        var moved: [Page] = []
        func collect(_ p: Page) {
            moved.append(p)
            PageStore.children(of: p, in: container.mainContext).forEach(collect)
        }
        collect(root)
        for p in moved where p.zoneName != zoneName {
            privateEngine?.state.add(pendingRecordZoneChanges: [.deleteRecord(recordID(p))])
            applyingRemote = true
            p.zoneName = zoneName
            p.ckSystemFields = nil
            applyingRemote = false
            privateEngine?.state.add(pendingRecordZoneChanges: [.saveRecord(recordID(p))])
        }
        try? container.mainContext.save()
    }

    // MARK: - Teams

    /// Ein Mitglied eines Teams (Teilnehmer der iCloud-Freigabe).
    struct TeamMember: Identifiable, Hashable {
        let id: String
        let name: String
        let isOwner: Bool
        let isMe: Bool
        let accepted: Bool
    }

    /// Verschiebt ein eigenes, nicht geteiltes Projekt in ein eigenes Team. Alle Mitglieder sehen es danach.
    @MainActor
    func moveIntoTeam(_ page: Page, team: Page) async throws {
        guard team.isTeam, !team.isSharedWithMe, !page.isSharedWithMe, page.uid != team.uid else { throw ShareError.notOwner }
        page.parentID = team.uid
        page.spaceRaw = Space.personal.rawValue
        if team.isShared {
            moveSubtree(page, toZone: team.zoneName)
            try await privateEngine?.sendChanges()
        } else {
            try? container.mainContext.save()
        }
    }

    /// Liest die Freigabe eines Teams aus iCloud.
    @MainActor
    private func teamShare(_ team: Page) async throws -> CKShare? {
        guard team.isShared else { return nil }
        let db = team.isSharedWithMe ? ckContainer.sharedCloudDatabase : ckContainer.privateCloudDatabase
        let id = CKRecord.ID(recordName: CKRecordNameZoneWideShare, zoneID: Self.zoneID(team.zoneName, team.zoneOwner))
        do { return try await db.record(for: id) as? CKShare } catch let e as CKError where e.code == .unknownItem { return nil }
    }

    /// Mitglieder eines Teams, Besitzer zuerst.
    @MainActor
    func members(of team: Page) async throws -> [TeamMember] {
        guard let share = try await teamShare(team) else { return [] }
        let me = share.currentUserParticipant
        let list = share.participants.map { p -> TeamMember in
            let id = p.userIdentity.userRecordID?.recordName ?? p.userIdentity.lookupInfo?.emailAddress ?? UUID().uuidString
            var name = p.userIdentity.nameComponents.map { PersonNameComponentsFormatter.localizedString(from: $0, style: .default) } ?? ""
            if name.isEmpty { name = p.userIdentity.lookupInfo?.emailAddress ?? p.userIdentity.lookupInfo?.phoneNumber ?? "" }
            if name.isEmpty { name = String(localized: "Unbekannt", comment: "Team-Mitglied ohne bekannten Namen") }
            return TeamMember(id: id, name: name, isOwner: p.role == .owner, isMe: p == me, accepted: p.acceptanceStatus == .accepted)
        }
        return list.sorted { ($0.isOwner ? 0 : 1, $0.name) < ($1.isOwner ? 0 : 1, $1.name) }
    }

    /// Entfernt ein Mitglied aus einem eigenen Team.
    @MainActor
    func remove(_ member: TeamMember, from team: Page) async throws {
        guard !team.isSharedWithMe, let share = try await teamShare(team) else { throw ShareError.notOwner }
        guard let p = share.participants.first(where: { $0.userIdentity.userRecordID?.recordName == member.id || $0.userIdentity.lookupInfo?.emailAddress == member.id }), p.role != .owner else { return }
        share.removeParticipant(p)
        _ = try await ckContainer.privateCloudDatabase.modifyRecords(saving: [share], deleting: [])
    }

    /// Beendet die Freigabe: Eingeladene verlieren den Zugriff, das Projekt bleibt beim Besitzer.
    @MainActor
    func stopSharing(_ root: Page) async throws {
        guard !root.isSharedWithMe, root.isShared else { return }
        let zoneID = Self.zoneID(root.zoneName, CKCurrentUserDefaultName)
        _ = try await ckContainer.privateCloudDatabase.modifyRecords(saving: [], deleting: [CKRecord.ID(recordName: CKRecordNameZoneWideShare, zoneID: zoneID)])
        root.shareURL = nil
        try? container.mainContext.save()
    }

    /// Nimmt eine Einladung an. Liefert den Projektnamen.
    @MainActor
    func accept(shareURL: URL) async throws -> String {
        let meta = try await ckContainer.shareMetadata(for: shareURL)
        let title = meta.share[CKShare.SystemFieldKey.title] as? String ?? String(localized: "Projekt", comment: "Vorlage / Standardname eines geteilten Projekts")
        if meta.participantRole != .owner {
            _ = try await ckContainer.accept(meta)
        }
        try await sharedEngine?.fetchChanges()
        return title
    }

    /// Verlässt ein Projekt, zu dem man eingeladen wurde.
    @MainActor
    func leave(_ root: Page) async throws {
        guard root.isSharedWithMe else { return }
        let zoneID = Self.zoneID(root.zoneName, root.zoneOwner)
        _ = try await ckContainer.sharedCloudDatabase.modifyRecordZones(saving: [], deleting: [zoneID])
        removeZone(zoneID)
    }

    @MainActor
    private func removeZone(_ zoneID: CKRecordZone.ID) {
        let ctx = container.mainContext
        let name = zoneID.zoneName, owner = zoneID.ownerName
        let d = FetchDescriptor<Page>(predicate: #Predicate { $0.zoneName == name && $0.zoneOwner == owner })
        // Vorherigen Wert zurücksetzen: removeZone läuft auch mitten in handleSent, das applyingRemote selbst setzt.
        let vorher = applyingRemote
        applyingRemote = true
        ((try? ctx.fetch(d)) ?? []).forEach { ctx.delete($0) }
        try? ctx.save()
        applyingRemote = vorher
    }

    /// Eigener Freigabe-Bereich fehlt in dieser iCloud-Umgebung (z. B. nach einem Wechsel zwischen Entwicklungs- und
    /// Store-Build): Projekt samt Unterseiten zurück in den eigenen Bereich holen und dort neu hochladen. Geteilt ist
    /// es dann nicht mehr und kann neu geteilt werden. Läuft innerhalb von handleSent (applyingRemote ist gesetzt).
    @MainActor
    private func moveToDefaultZone(from zoneName: String, engine: CKSyncEngine) {
        let owner = CKCurrentUserDefaultName
        let d = FetchDescriptor<Page>(predicate: #Predicate { $0.zoneName == zoneName && $0.zoneOwner == owner })
        for p in (try? container.mainContext.fetch(d)) ?? [] {
            p.zoneName = Self.defaultZone
            p.shareURL = nil
            p.ckSystemFields = nil
            engine.state.add(pendingRecordZoneChanges: [.saveRecord(recordID(p))])
        }
    }

    // MARK: CKSyncEngineDelegate

    func handleEvent(_ event: CKSyncEngine.Event, syncEngine: CKSyncEngine) async {
        let shared = isShared(syncEngine)
        switch event {
        case .stateUpdate(let e):
            if let data = try? JSONEncoder().encode(e.stateSerialization) {
                try? data.write(to: Self.stateURL(shared ? Self.sharedStateFile : Self.privateStateFile), options: .atomic)
            }
        case .accountChange(let e):
            if case .signIn = e.changeType, !shared {
                await MainActor.run {
                    syncEngine.state.add(pendingDatabaseChanges: [.saveZone(CKRecordZone(zoneID: Self.zoneID(Self.defaultZone, CKCurrentUserDefaultName)))])
                    enqueueAll()
                }
            }
        case .fetchedDatabaseChanges(let e):
            // Freigabe beendet oder Projekt verlassen: lokale Kopie entfernen.
            let removed = e.deletions.map(\.zoneID)
            if shared, !removed.isEmpty { await MainActor.run { removed.forEach(removeZone) } }
        case .fetchedRecordZoneChanges(let e):
            let records = e.modifications.map(\.record)
            let deletions = e.deletions.map(\.recordID)
            await MainActor.run { apply(records: records, deletions: deletions, engine: syncEngine) }
        case .sentRecordZoneChanges(let e):
            await MainActor.run { handleSent(e, engine: syncEngine) }
        case .sentDatabaseChanges(let e):
            for failed in e.failedZoneSaves { log.error("Bereich konnte nicht angelegt werden: \(failed.error)") }
        case .didFetchChanges, .didSendChanges:
            await MainActor.run { status.lastSync = Date(); status.lastError = nil }
        default:
            break
        }
    }

    func nextRecordZoneChangeBatch(_ context: CKSyncEngine.SendChangesContext, syncEngine: CKSyncEngine) async -> CKSyncEngine.RecordZoneChangeBatch? {
        let pending = syncEngine.state.pendingRecordZoneChanges.filter { context.options.scope.contains($0) }
        guard !pending.isEmpty else { return nil }
        return await CKSyncEngine.RecordZoneChangeBatch(pendingChanges: pending) { id in
            await MainActor.run { self.record(for: id) }
        }
    }

    // MARK: Datensätze bauen und anwenden

    @MainActor
    private func page(_ uid: String) -> Page? {
        let d = FetchDescriptor<Page>(predicate: #Predicate { $0.uid == uid })
        return try? container.mainContext.fetch(d).first
    }

    @MainActor
    private func record(for id: CKRecord.ID) -> CKRecord? {
        guard let p = page(id.recordName), p.zoneName == id.zoneID.zoneName else { return nil }
        let rec: CKRecord
        if let sys = p.ckSystemFields, let coder = try? NSKeyedUnarchiver(forReadingFrom: sys) {
            coder.requiresSecureCoding = true
            rec = CKRecord(coder: coder) ?? CKRecord(recordType: Self.recordType, recordID: id)
            coder.finishDecoding()
        } else {
            rec = CKRecord(recordType: Self.recordType, recordID: id)
        }
        rec["title"] = p.title
        rec["icon"] = p.icon
        rec["kind"] = p.kindRaw
        rec["parentID"] = p.parentID ?? ""
        rec["space"] = p.spaceRaw
        rec["sortIndex"] = p.sortIndex
        rec["isFavorite"] = p.isFavorite ? 1 : 0
        rec["isLocked"] = p.isLocked ? 1 : 0
        rec["isFullWidth"] = p.isFullWidth ? 1 : 0
        rec["coverIndex"] = p.coverIndex
        rec["createdAt"] = p.createdAt
        rec["updatedAt"] = p.updatedAt
        rec["trashedAt"] = p.trashedAt
        rec["content"] = SyncContent.encode(p)
        rec["contentVersion"] = 1
        return rec
    }

    @MainActor
    private func storeSystemFields(_ rec: CKRecord, on p: Page) {
        let coder = NSKeyedArchiver(requiringSecureCoding: true)
        rec.encodeSystemFields(with: coder)
        coder.finishEncoding()
        p.ckSystemFields = coder.encodedData
    }

    @MainActor
    private func apply(records: [CKRecord], deletions: [CKRecord.ID], engine: CKSyncEngine) {
        let ctx = container.mainContext
        applyingRemote = true
        defer { applyingRemote = false }
        for rec in records where rec.recordType == Self.recordType {
            let uid = rec.recordID.recordName
            let remoteUpdated = rec["updatedAt"] as? Date ?? .distantPast
            let p: Page
            var eigeneBloecke: [Block]?
            if let existing = page(uid) {
                p = existing
                // Datensatz aus einem alten Bereich nach dem Umzug: ignorieren.
                if p.zoneName != rec.recordID.zoneID.zoneName && p.zoneName.hasPrefix("share-") && !isShared(engine) { continue }
                if uid == PageStore.inboxUID && p.ckSystemFields == nil {
                    // Eingang, den dieses Gerät selbst angelegt und noch nie abgeglichen hat, trifft auf den Eingang
                    // eines anderen Geräts (gleiche feste Kennung): zusammenführen statt „neuester gewinnt“.
                    eigeneBloecke = p.blocks
                } else if p.updatedAt > remoteUpdated {
                    storeSystemFields(rec, on: p)
                    engine.state.add(pendingRecordZoneChanges: [.saveRecord(rec.recordID)])
                    continue
                }
            } else {
                p = Page()
                p.uid = uid
                ctx.insert(p)
            }
            p.zoneName = rec.recordID.zoneID.zoneName
            p.zoneOwner = rec.recordID.zoneID.ownerName
            p.title = rec["title"] as? String ?? ""
            p.icon = rec["icon"] as? String ?? "📄"
            p.kindRaw = rec["kind"] as? String ?? PageKind.document.rawValue
            let parent = rec["parentID"] as? String ?? ""
            p.parentID = parent.isEmpty ? nil : parent
            p.spaceRaw = rec["space"] as? String ?? Space.personal.rawValue
            p.sortIndex = rec["sortIndex"] as? Double ?? 0
            p.isFavorite = (rec["isFavorite"] as? Int64 ?? 0) != 0
            p.isLocked = (rec["isLocked"] as? Int64 ?? 0) != 0
            p.isFullWidth = (rec["isFullWidth"] as? Int64 ?? 0) != 0
            p.coverIndex = Int(rec["coverIndex"] as? Int64 ?? -1)
            p.createdAt = rec["createdAt"] as? Date ?? Date()
            p.trashedAt = rec["trashedAt"] as? Date
            SyncContent.decode(rec["content"] as? String ?? "", into: p)
            p.updatedAt = remoteUpdated
            storeSystemFields(rec, on: p)
            if let eigene = eigeneBloecke {
                let alle = PageStore.mergedInbox(remote: p.blocks, local: eigene)
                if alle.count > p.blocks.count {
                    p.blocks = alle   // setzt updatedAt auf jetzt
                    engine.state.add(pendingRecordZoneChanges: [.saveRecord(rec.recordID)])
                }
            }
        }
        for id in deletions {
            if let p = page(id.recordName), p.zoneName == id.zoneID.zoneName { ctx.delete(p) }
        }
        try? ctx.save()
    }

    @MainActor
    private func handleSent(_ e: CKSyncEngine.Event.SentRecordZoneChanges, engine: CKSyncEngine) {
        applyingRemote = true
        defer { applyingRemote = false }
        for rec in e.savedRecords {
            if let p = page(rec.recordID.recordName), p.zoneName == rec.recordID.zoneID.zoneName { storeSystemFields(rec, on: p) }
        }
        for failed in e.failedRecordSaves {
            let id = failed.record.recordID
            switch failed.error.code {
            case .serverRecordChanged:
                if let server = failed.error.serverRecord {
                    applyingRemote = false
                    apply(records: [server], deletions: [], engine: engine)
                    applyingRemote = true
                }
            case .zoneNotFound:
                if isShared(engine) {
                    // Freigabe gibt es nicht mehr (beendet, verlassen oder andere iCloud-Umgebung): lokale Kopie entfernen.
                    removeZone(id.zoneID)
                } else if id.zoneID.zoneName.hasPrefix("share-") {
                    moveToDefaultZone(from: id.zoneID.zoneName, engine: engine)
                } else {
                    engine.state.add(pendingDatabaseChanges: [.saveZone(CKRecordZone(zoneID: id.zoneID))])
                    engine.state.add(pendingRecordZoneChanges: [.saveRecord(id)])
                }
            case .unknownItem:
                if let p = page(id.recordName) { p.ckSystemFields = nil }
                engine.state.add(pendingRecordZoneChanges: [.saveRecord(id)])
            case .networkFailure, .networkUnavailable, .zoneBusy, .serviceUnavailable, .notAuthenticated, .requestRateLimited:
                break
            default:
                log.error("Senden fehlgeschlagen \(id.recordName): \(failed.error)")
                status.lastError = failed.error.localizedDescription
            }
        }
        try? container.mainContext.save()
    }
}

/// Inhalt einer Seite als JSON-Text für CloudKit (ISO-8601-Datumswerte).
enum SyncContent {
    struct Doc: Codable { var blocks: [Block] }

    static func encode(_ p: Page) -> String {
        let e = JSONEncoder()
        e.dateEncodingStrategy = .iso8601
        e.outputFormatting = [.sortedKeys]
        let data: Data?
        if p.kind == .database { data = try? e.encode(p.database) } else { data = try? e.encode(Doc(blocks: p.blocks)) }
        return data.flatMap { String(data: $0, encoding: .utf8) } ?? ""
    }

    static func decode(_ s: String, into p: Page) {
        guard let data = s.data(using: .utf8), !data.isEmpty else { return }
        let d = JSONDecoder()
        d.dateDecodingStrategy = .iso8601
        if p.kind == .database {
            if let db = try? d.decode(DatabaseModel.self, from: data) { p.databaseData = try? JSONEncoder().encode(db) }
        } else if let doc = try? d.decode(Doc.self, from: data) {
            p.blocksData = try? JSONEncoder().encode(doc.blocks)
        }
    }
}
