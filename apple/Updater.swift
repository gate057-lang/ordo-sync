#if DEBUG
// Nur im Entwicklungs-Build (Richtlinie 2.5.19): Die ganze Datei fehlt im Store-Programm.
// Texte bewusst unübersetzt als feste Zeichenketten, damit sie nicht in den String-Katalog
// (Shared/Localizable.xcstrings) und damit in die Übersetzungsdateien des Store-Bündels geraten.
import Foundation
import Security
import Observation
import SwiftUI

/// Prüft auf GitHub, ob es eine neuere Version von Ordo gibt.
/// Installiert wird über TestFlight (iPhone, iPad, Mac) – iOS erlaubt Apps nicht, sich selbst zu ersetzen.
@MainActor
@Observable
final class Updater {
    static let repo = "gate057-lang/ordo"

    enum State: Equatable {
        case idle, checking
        case upToDate
        case available(version: String, notes: String)
        case failed(String)
    }

    var state: State = .idle
    var lastCheck: Date?

    var hasToken: Bool { Keychain.read() != nil }

    func check() async {
        state = .checking
        var req = URLRequest(url: URL(string: "https://api.github.com/repos/\(Self.repo)/releases/latest")!)
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        if let token = Keychain.read() {
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        }
        do {
            let (data, resp) = try await URLSession.shared.data(for: req)
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            lastCheck = Date()
            if code == 404 {
                state = hasToken ? .upToDate : .failed("Kein Zugriff auf das private Repository. Hinterlege einen GitHub-Token mit Leserecht.")
                return
            }
            guard code == 200 else {
                state = .failed("GitHub antwortet mit Status \(code).")
                return
            }
            struct Release: Decodable { let tag_name: String; let body: String? }
            let rel = try JSONDecoder().decode(Release.self, from: data)
            let latest = rel.tag_name.trimmingCharacters(in: CharacterSet(charactersIn: "vV"))
            state = Self.isNewer(latest, than: AppVersion.kurz) ? .available(version: latest, notes: rel.body ?? "") : .upToDate
        } catch {
            state = .failed("Keine Verbindung zu GitHub.")
        }
    }

    static func isNewer(_ a: String, than b: String) -> Bool {
        let x = a.split(separator: ".").map { Int($0) ?? 0 }
        let y = b.split(separator: ".").map { Int($0) ?? 0 }
        for i in 0..<max(x.count, y.count) {
            let l = i < x.count ? x[i] : 0, r = i < y.count ? y[i] : 0
            if l != r { return l > r }
        }
        return false
    }
}

/// Speichert den GitHub-Token nur im Schlüsselbund dieses Geräts.
enum Keychain {
    private static let service = "com.e472d4wgb2.ordo.github"

    static func save(_ token: String) {
        delete()
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: service,
                                kSecAttrAccount as String: "token",
                                kSecValueData as String: Data(token.utf8),
                                kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        SecItemAdd(q as CFDictionary, nil)
    }

    static func read() -> String? {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: service,
                                kSecAttrAccount as String: "token",
                                kSecReturnData as String: true]
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return nil }
        return String(data: d, encoding: .utf8)
    }

    static func delete() {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                kSecAttrService as String: service,
                                kSecAttrAccount as String: "token"]
        SecItemDelete(q as CFDictionary)
    }
}

/// Abschnitt „Updates (Entwicklung)“ in den Einstellungen des Entwicklungs-Builds.
struct EntwicklerUpdateBereich: View {
    @Environment(Updater.self) private var updater
    @Environment(\.openURL) private var openURL
    @AppStorage("autoUpdateCheck") private var autoUpdateCheck = true
    @State private var tokenInput = ""

    /// Feste, unübersetzte Zeichenkette (StringProtocol-Varianten der SwiftUI-Initialisierer).
    private func fest(_ s: String) -> String { s }

    var body: some View {
        Section {
            LabeledContent(fest("Installierte Version"), value: "\(AppVersion.kurz) (\(AppVersion.build))")
            status
            Button(fest("Nach Updates suchen"), systemImage: "arrow.triangle.2.circlepath") {
                Task { await updater.check() }
            }
            .disabled(updater.state == .checking)
            Toggle(fest("Beim Start automatisch prüfen"), isOn: $autoUpdateCheck)
            if updater.hasToken {
                Button(fest("GitHub-Token entfernen"), role: .destructive) { Keychain.delete(); tokenInput = "" }
            } else {
                SecureField(fest("GitHub-Token (nur Lesen)"), text: $tokenInput)
                Button(fest("Token im Schlüsselbund speichern")) { Keychain.save(tokenInput); tokenInput = "" }
                    .disabled(tokenInput.isEmpty)
            }
        } header: {
            Text(verbatim: "Updates (Entwicklung)")
        } footer: {
            Text(verbatim: "Nur im Entwicklungs-Build. Vergleicht die Version mit dem neuesten Release auf GitHub; installiert wird über TestFlight.")
        }
    }

    @ViewBuilder
    private var status: some View {
        switch updater.state {
        case .idle:
            EmptyView()
        case .checking:
            HStack { ProgressView().controlSize(.small); Text(verbatim: "Suche nach Updates …") }
        case .upToDate:
            Label(fest("Ordo ist aktuell"), systemImage: "checkmark.circle").foregroundStyle(.green)
        case .available(let v, let notes):
            VStack(alignment: .leading, spacing: 6) {
                Label(fest("Version \(v) ist verfügbar"), systemImage: "arrow.down.circle.fill").foregroundStyle(.tint)
                if !notes.isEmpty { Text(verbatim: notes).font(.caption).foregroundStyle(.secondary).lineLimit(6) }
                Button(fest("In TestFlight aktualisieren")) {
                    if let url = URL(string: "itms-beta://") { openURL(url) }
                }
                .buttonStyle(.borderedProminent)
            }
        case .failed(let msg):
            Label(fest(msg), systemImage: "exclamationmark.triangle").foregroundStyle(.orange)
        }
    }
}
#endif
