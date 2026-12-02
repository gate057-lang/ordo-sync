import Foundation
import SwiftData
import SwiftUI

enum AppConfig {
    static let containerID = "iCloud.com.e472d4wgb2.ordo"

    /// iCloud-Umgebung dieses Builds: Entwicklungs-Builds (Xcode, scripts/install.sh) nutzen „development“,
    /// TestFlight und App Store „production“. Erkannt am eingebetteten Bereitstellungsprofil
    /// (iOS-Store-Builds haben keins, Mac-Store-Builds eins mit „production“).
    static let cloudEnvironment: String = {
        #if os(macOS)
        let url = Bundle.main.bundleURL.appendingPathComponent("Contents/embedded.provisionprofile")
        #else
        let url = Bundle.main.bundleURL.appendingPathComponent("embedded.mobileprovision")
        #endif
        guard let data = try? Data(contentsOf: url) else { return "production" }
        // Das Profil ist eine signierte Hülle; die Eigenschaftsliste steht darin als Klartext.
        let text = String(decoding: data, as: UTF8.self)
        guard let a = text.range(of: "<?xml"), let b = text.range(of: "</plist>", range: a.upperBound..<text.endIndex),
              let plist = try? PropertyListSerialization.propertyList(from: Data(text[a.lowerBound..<b.upperBound].utf8), format: nil) as? [String: Any],
              let ent = plist["Entitlements"] as? [String: Any] else { return "production" }
        let aps = (ent["aps-environment"] ?? ent["com.apple.developer.aps-environment"]) as? String
        return aps == "development" ? "development" : "production"
    }()
}

enum PageKind: String, Codable {
    case document, database
}

enum Space: String, CaseIterable, Identifiable, Codable {
    // Rohwerte werden gespeichert und synchronisiert (auch mit Android) – nie übersetzen.
    case personal = "Persönlich"
    case projects = "Projekte"
    var id: String { rawValue }
    /// Angezeigter Name in der Sprache des Systems.
    var title: String {
        switch self {
        case .personal: String(localized: "Persönlich", comment: "Bereich in der Seitenleiste")
        case .projects: String(localized: "Projekte", comment: "Bereich in der Seitenleiste")
        }
    }
}

/// Eine Seite (Dokument oder Datenbank). Alle Eigenschaften haben Standardwerte,
/// damit SwiftData das Modell mit CloudKit synchronisieren kann.
@Model
final class Page {
    var uid: String = UUID().uuidString
    var title: String = ""
    var icon: String = "📄"
    var kindRaw: String = PageKind.document.rawValue
    var parentID: String?
    var spaceRaw: String = Space.personal.rawValue
    var sortIndex: Double = 0
    var isFavorite: Bool = false
    var isLocked: Bool = false
    var isFullWidth: Bool = false
    var coverIndex: Int = -1
    var createdAt: Date = Date()
    var updatedAt: Date = Date()
    var trashedAt: Date?
    var blocksData: Data?
    var databaseData: Data?
    /// CloudKit-Systemfelder (Änderungsmarke) für konfliktfreies Hochladen.
    var ckSystemFields: Data?
    /// CloudKit-Bereich (Zone): „Ordo“ für normale Seiten, „share-<uid>“ für geteilte Projekte.
    var zoneName: String = "Ordo"
    /// Besitzer der Zone: eigener Bereich = "__defaultOwner__", sonst die Kennung der einladenden Person.
    var zoneOwner: String = "__defaultOwner__"
    /// Freigabe-Adresse, wenn dieses Projekt geteilt wurde.
    var shareURL: String?

    var isSharedWithMe: Bool { zoneOwner != "__defaultOwner__" }
    /// Bereichs-Kennung eines Teams (gespeichert in `spaceRaw`, auch auf Android – nie übersetzen).
    static let teamSpace = "Team"
    /// Oberste Seite eines Teams: ein freigegebener Bereich mit mehreren Projekten und Mitgliedern.
    var isTeam: Bool { spaceRaw == Page.teamSpace && parentID == nil }
    var isShared: Bool { zoneName != "Ordo" }

    init(title: String = "", icon: String = "📄", kind: PageKind = .document, parentID: String? = nil, space: Space = .personal) {
        self.uid = UUID().uuidString
        self.title = title
        self.icon = icon
        self.kindRaw = kind.rawValue
        self.parentID = parentID
        self.spaceRaw = space.rawValue
        self.sortIndex = Date().timeIntervalSince1970
        self.createdAt = Date()
        self.updatedAt = Date()
    }

    var kind: PageKind {
        get { PageKind(rawValue: kindRaw) ?? .document }
        set { kindRaw = newValue.rawValue }
    }

    var space: Space {
        get { Space(rawValue: spaceRaw) ?? .personal }
        set { spaceRaw = newValue.rawValue }
    }

    var displayTitle: String { title.isEmpty ? String(localized: "Ohne Titel") : title }

    var blocks: [Block] {
        get {
            guard let blocksData, let list = try? JSONDecoder().decode([Block].self, from: blocksData) else { return [] }
            return list
        }
        set {
            blocksData = try? JSONEncoder().encode(newValue)
            updatedAt = Date()
        }
    }

    var database: DatabaseModel {
        get {
            guard let databaseData, let db = try? JSONDecoder().decode(DatabaseModel.self, from: databaseData) else { return .blank() }
            return db
        }
        set {
            databaseData = try? JSONEncoder().encode(newValue)
            updatedAt = Date()
        }
    }

    var plainText: String {
        blocks.map { $0.text + " " + $0.detail }.joined(separator: " ")
    }
}

// MARK: - Blöcke

enum BlockType: String, Codable, CaseIterable, Identifiable {
    case text, heading1, heading2, heading3, todo, bullet, numbered, quote, callout, code, divider, toggle
    var id: String { rawValue }

    var label: String {
        switch self {
        case .text: String(localized: "Text", comment: "Block- und Feldtyp")
        case .heading1: String(localized: "Überschrift 1", comment: "Blocktyp")
        case .heading2: String(localized: "Überschrift 2", comment: "Blocktyp")
        case .heading3: String(localized: "Überschrift 3", comment: "Blocktyp")
        case .todo: String(localized: "Aufgabe", comment: "Blocktyp / Aufgabe")
        case .bullet: String(localized: "Aufzählung", comment: "Blocktyp")
        case .numbered: String(localized: "Nummerierte Liste", comment: "Blocktyp")
        case .quote: String(localized: "Zitat", comment: "Blocktyp")
        case .callout: String(localized: "Hinweis", comment: "Blocktyp (Hinweiskasten)")
        case .code: String(localized: "Code", comment: "Blocktyp (Quellcode)")
        case .divider: String(localized: "Trennlinie", comment: "Blocktyp")
        case .toggle: String(localized: "Aufklappbar", comment: "Blocktyp (aufklappbarer Abschnitt)")
        }
    }

    var symbol: String {
        switch self {
        case .text: "text.alignleft"
        case .heading1: "textformat.size.larger"
        case .heading2: "textformat.size"
        case .heading3: "textformat.size.smaller"
        case .todo: "checkmark.square"
        case .bullet: "list.bullet"
        case .numbered: "list.number"
        case .quote: "text.quote"
        case .callout: "lightbulb"
        case .code: "chevron.left.forwardslash.chevron.right"
        case .divider: "minus"
        case .toggle: "chevron.right.circle"
        }
    }

    var placeholder: String {
        switch self {
        case .text: String(localized: "Tippe „/“ für Befehle", comment: "Platzhalter in einem leeren Textblock")
        case .todo: String(localized: "Aufgabe", comment: "Blocktyp / Aufgabe")
        case .toggle: String(localized: "Aufklappbarer Titel", comment: "Platzhalter eines aufklappbaren Blocks")
        default: label
        }
    }
}

struct Block: Codable, Identifiable, Hashable {
    var id: String = UUID().uuidString
    var type: BlockType = .text
    var text: String = ""
    var checked: Bool = false
    var isOpen: Bool = false
    var detail: String = ""

    init(id: String = UUID().uuidString, type: BlockType = .text, text: String = "", checked: Bool = false, isOpen: Bool = false, detail: String = "") {
        self.id = id; self.type = type; self.text = text; self.checked = checked; self.isOpen = isOpen; self.detail = detail
    }

    /// Tolerant gegenüber fehlenden Feldern (z. B. von der Android-App).
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(String.self, forKey: .id) ?? UUID().uuidString
        type = (try? c.decodeIfPresent(BlockType.self, forKey: .type)) ?? .text
        text = try c.decodeIfPresent(String.self, forKey: .text) ?? ""
        checked = try c.decodeIfPresent(Bool.self, forKey: .checked) ?? false
        isOpen = try c.decodeIfPresent(Bool.self, forKey: .isOpen) ?? false
        detail = try c.decodeIfPresent(String.self, forKey: .detail) ?? ""
    }
}

// MARK: - Datenbanken

enum FieldType: String, Codable, CaseIterable, Identifiable {
    case text, number, select, date, checkbox, url, rating, signature
    var id: String { rawValue }
    var label: String {
        switch self {
        case .text: String(localized: "Text", comment: "Block- und Feldtyp")
        case .number: String(localized: "Zahl", comment: "Feldtyp")
        case .select: String(localized: "Auswahl", comment: "Feldtyp")
        case .date: String(localized: "Datum", comment: "Feldtyp / Feldname")
        case .checkbox: String(localized: "Checkbox", comment: "Feldtyp")
        case .url: String(localized: "Link", comment: "Feldtyp / Feldname")
        case .rating: String(localized: "Bewertung", comment: "Feldtyp / Feldname")
        case .signature: String(localized: "Abzeichnen", comment: "Feldtyp und Knopf zum Abzeichnen")
        }
    }
    var symbol: String {
        switch self {
        case .text: "textformat"
        case .number: "number"
        case .select: "chevron.down.circle"
        case .date: "calendar"
        case .checkbox: "checkmark.square"
        case .url: "link"
        case .rating: "star"
        case .signature: "signature"
        }
    }
}

enum TagColor: String, Codable, CaseIterable {
    case gray, blue, green, yellow, orange, red, purple, pink
    var color: Color {
        switch self {
        case .gray: .gray
        case .blue: .blue
        case .green: .green
        case .yellow: .yellow
        case .orange: .orange
        case .red: .red
        case .purple: .purple
        case .pink: .pink
        }
    }
    /// Schriftfarbe auf der 16-%-Tönung von `color`: mindestens 4,5:1 in heller und dunkler Darstellung (Barrierefreiheit: Kontrast).
    var text: Color {
        switch self {
        case .gray: Color(hell: 0x69696E, dunkel: 0xA8A8AC)
        case .blue: Color(hell: 0x0063CF, dunkel: 0x4FA7FF)
        case .green: Color(hell: 0x207C38, dunkel: 0x30D158)
        case .yellow: Color(hell: 0x876C00, dunkel: 0xFFD60A)
        case .orange: Color(hell: 0x9E5C00, dunkel: 0xFF9F0A)
        case .red: Color(hell: 0xCE0B00, dunkel: 0xFF7A72)
        case .purple: Color(hell: 0x9C29D6, dunkel: 0xD087F6)
        case .pink: Color(hell: 0xCB0027, dunkel: 0xFF7490)
        }
    }
}

struct FieldOption: Codable, Identifiable, Hashable {
    var id: String = UUID().uuidString
    var name: String
    var color: TagColor = .gray
}

struct Field: Codable, Identifiable, Hashable {
    var id: String = UUID().uuidString
    var name: String
    var type: FieldType
    var options: [FieldOption] = []
}

struct Row: Codable, Identifiable, Hashable {
    var id: String = UUID().uuidString
    var values: [String: String] = [:]
    var notes: String = ""
    var created: Date = Date()

    init(id: String = UUID().uuidString, values: [String: String] = [:], notes: String = "", created: Date = Date()) {
        self.id = id; self.values = values; self.notes = notes; self.created = created
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(String.self, forKey: .id) ?? UUID().uuidString
        values = try c.decodeIfPresent([String: String].self, forKey: .values) ?? [:]
        notes = try c.decodeIfPresent(String.self, forKey: .notes) ?? ""
        created = (try? c.decodeIfPresent(Date.self, forKey: .created)) ?? Date()
    }
}

enum DBViewKind: String, Codable, CaseIterable, Identifiable {
    case table, list, board, calendar
    var id: String { rawValue }
    var label: String {
        switch self {
        case .table: String(localized: "Tabelle", comment: "Datenbank-Ansicht")
        case .list: String(localized: "Liste", comment: "Datenbank-Ansicht")
        case .board: String(localized: "Board", comment: "Datenbank-Ansicht (Kanban)")
        case .calendar: String(localized: "Kalender", comment: "Datenbank-Ansicht")
        }
    }
    var symbol: String {
        switch self {
        case .table: "tablecells"
        case .list: "list.bullet.rectangle"
        case .board: "rectangle.split.3x1"
        case .calendar: "calendar"
        }
    }
}

struct DatabaseModel: Codable, Hashable {
    var fields: [Field]
    var rows: [Row] = []
    var view: DBViewKind = .table
    var groupFieldID: String?
    var dateFieldID: String?
    var summary: String = ""

    init(fields: [Field], rows: [Row] = [], view: DBViewKind = .table, groupFieldID: String? = nil, dateFieldID: String? = nil, summary: String = "") {
        self.fields = fields; self.rows = rows; self.view = view; self.groupFieldID = groupFieldID; self.dateFieldID = dateFieldID; self.summary = summary
    }

    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        fields = try c.decode([Field].self, forKey: .fields)
        rows = try c.decodeIfPresent([Row].self, forKey: .rows) ?? []
        view = (try? c.decodeIfPresent(DBViewKind.self, forKey: .view)) ?? .table
        groupFieldID = try? c.decodeIfPresent(String.self, forKey: .groupFieldID)
        dateFieldID = try? c.decodeIfPresent(String.self, forKey: .dateFieldID)
        summary = (try? c.decodeIfPresent(String.self, forKey: .summary)) ?? ""
    }

    /// Statusfeld für neue Datenbanken und das Board (Namen in der Sprache des Systems; vorhandene Daten bleiben unverändert).
    static func defaultStatusField() -> Field {
        Field(name: String(localized: "Status", comment: "Feldname"), type: .select, options: [
            FieldOption(name: String(localized: "Offen", comment: "Status-Option / Eintrag wieder öffnen"), color: .gray),
            FieldOption(name: String(localized: "In Arbeit", comment: "Status-Option"), color: .orange),
            FieldOption(name: String(localized: "Fertig", comment: "Status-Option / Knopf zum Schließen"), color: .green),
        ])
    }

    static func blank() -> DatabaseModel {
        DatabaseModel(fields: [
            Field(name: String(localized: "Name", comment: "Feldname"), type: .text),
            defaultStatusField(),
            Field(name: String(localized: "Datum", comment: "Feldtyp / Feldname"), type: .date),
            Field(name: String(localized: "Notiz", comment: "Feldname / Art der Schnellnotiz"), type: .text),
        ])
    }

    var titleField: Field { fields[0] }
    var groupField: Field? {
        if let id = groupFieldID, let f = fields.first(where: { $0.id == id && $0.type == .select }) { return f }
        return fields.first { $0.type == .select }
    }
    var dateField: Field? {
        if let id = dateFieldID, let f = fields.first(where: { $0.id == id && $0.type == .date }) { return f }
        return fields.first { $0.type == .date }
    }

    func title(of row: Row) -> String {
        let t = row.values[titleField.id] ?? ""
        return t.isEmpty ? String(localized: "Ohne Titel") : t
    }

    func option(_ field: Field, for row: Row) -> FieldOption? {
        guard let v = row.values[field.id] else { return nil }
        return field.options.first { $0.id == v }
    }

    /// Text eines Feldes für Suche und Export.
    func display(_ field: Field, for row: Row) -> String {
        let v = row.values[field.id] ?? ""
        switch field.type {
        case .select: return option(field, for: row)?.name ?? ""
        case .checkbox: return v == "1" ? String(localized: "ja", comment: "Checkbox-Wert in Suche und Export") : String(localized: "nein", comment: "Checkbox-Wert in Suche und Export")
        case .date: return DateText.long(v)
        case .rating: return v.isEmpty ? "" : String(repeating: "★", count: Int(v) ?? 0)
        case .signature: return Signature(v)?.text ?? ""
        default: return v
        }
    }

    /// Gilt als erledigt, wenn die Gruppierung auf der letzten Option steht (z. B. „Erledigt“).
    func isDone(_ row: Row) -> Bool {
        if let g = groupField, let last = g.options.last { return row.values[g.id] == last.id }
        if let c = fields.first(where: { $0.type == .checkbox }) { return row.values[c.id] == "1" }
        return false
    }

    /// Lassen sich Einträge hier abhaken? Gleiche Bedingung wie in `setDone`: Statusfeld mit mindestens zwei Optionen
    /// oder eine Checkbox. Ohne beides ändert „Erledigt“ nichts (z. B. Datenbank nur mit Name und Datum).
    var canMarkDone: Bool {
        if let g = groupField, g.options.count > 1 { return true }
        return fields.contains { $0.type == .checkbox }
    }

    /// Setzt einen Eintrag auf „erledigt“ (letzte Status-Option bzw. Checkbox) oder wieder auf offen.
    mutating func setDone(_ rowID: String, _ done: Bool) {
        guard let i = rows.firstIndex(where: { $0.id == rowID }) else { return }
        if let g = groupField, g.options.count > 1 {
            rows[i].values[g.id] = done ? g.options.last!.id : g.options[max(0, g.options.count - 2)].id
        } else if let c = fields.first(where: { $0.type == .checkbox }) {
            rows[i].values[c.id] = done ? "1" : "0"
        }
    }
}

// MARK: - Datumshilfen

enum DateText {
    static let iso: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return f
    }()

    static func date(_ s: String?) -> Date? {
        guard let s, !s.isEmpty else { return nil }
        return iso.date(from: s)
    }

    static func string(_ d: Date) -> String { iso.string(from: d) }

    static func long(_ s: String?) -> String {
        guard let d = date(s) else { return "" }
        return d.formatted(.dateTime.day().month(.abbreviated).year())
    }

    static func short(_ s: String?) -> String {
        guard let d = date(s) else { return "" }
        return d.formatted(.dateTime.day().month(.abbreviated))
    }

    static func inDays(_ n: Int) -> String {
        string(Calendar.current.date(byAdding: .day, value: n, to: Date()) ?? Date())
    }
}

/// Abzeichnung: Wert „Name|ISO-8601-Zeitpunkt“.
struct Signature {
    let name: String
    let date: Date

    init?(_ value: String) {
        let parts = value.split(separator: "|", maxSplits: 1).map(String.init)
        guard parts.count == 2, let d = ISO8601DateFormatter().date(from: parts[1]) else { return nil }
        name = parts[0]
        date = d
    }

    static func make(name: String) -> String {
        "\(name)|\(ISO8601DateFormatter().string(from: Date()))"
    }

    var text: String { "\(name) · \(date.formatted(date: .abbreviated, time: .shortened))" }
}

/// Einladungslinks: https://ordo.moducura.de/i/<Code>#<Projektname>, Code = Base64URL der iCloud-Freigabeadresse.
enum InviteLink {
    static let base = "https://ordo.moducura.de/i/"

    static func make(shareURL: URL, name: String) -> URL {
        let code = Data(shareURL.absoluteString.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        let frag = name.addingPercentEncoding(withAllowedCharacters: .urlFragmentAllowed) ?? ""
        return URL(string: base + code + "#" + frag)!
    }

    /// Akzeptiert vollständige Links, ordo://invite/<Code>, „ordo-invite:<Code>“, den reinen Code oder eine iCloud-Freigabeadresse.
    static func shareURL(from input: String) -> URL? {
        var s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("https://www.icloud.com/share/") { return URL(string: s) }
        if let r = s.range(of: "#") { s = String(s[..<r.lowerBound]) }
        for prefix in [base, "ordo://invite/", "ordo-invite:"] where s.hasPrefix(prefix) { s = String(s.dropFirst(prefix.count)) }
        s = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s += "=" }
        guard let data = Data(base64Encoded: s), let str = String(data: data, encoding: .utf8), str.hasPrefix("https://") else { return nil }
        return URL(string: str)
    }
}
