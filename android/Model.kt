package com.e472d4wgb2.ordo.data

import android.content.Context
import androidx.annotation.StringRes
import com.e472d4wgb2.ordo.R
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Gemeinsames JSON-Format mit den Apple-Apps (docs/SYNC.md). */
val OrdoJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

fun newId(): String = UUID.randomUUID().toString().uppercase()

@Serializable
enum class BlockType {
    @SerialName("text") TEXT,
    @SerialName("heading1") HEADING1,
    @SerialName("heading2") HEADING2,
    @SerialName("heading3") HEADING3,
    @SerialName("todo") TODO,
    @SerialName("bullet") BULLET,
    @SerialName("numbered") NUMBERED,
    @SerialName("quote") QUOTE,
    @SerialName("callout") CALLOUT,
    @SerialName("code") CODE,
    @SerialName("divider") DIVIDER,
    @SerialName("toggle") TOGGLE;

    /** Anzeigename in der Gerätesprache (strings.xml); gespeichert wird nur der Typ (@SerialName). */
    @get:StringRes
    val labelRes: Int
        get() = when (this) {
            TEXT -> R.string.block_text; HEADING1 -> R.string.block_heading1; HEADING2 -> R.string.block_heading2; HEADING3 -> R.string.block_heading3
            TODO -> R.string.block_todo; BULLET -> R.string.block_bullet; NUMBERED -> R.string.block_numbered; QUOTE -> R.string.block_quote
            CALLOUT -> R.string.block_callout; CODE -> R.string.block_code; DIVIDER -> R.string.block_divider; TOGGLE -> R.string.block_toggle
        }
}

@Serializable
data class Block(
    val id: String = newId(),
    val type: BlockType = BlockType.TEXT,
    val text: String = "",
    val checked: Boolean = false,
    val isOpen: Boolean = false,
    val detail: String = "",
)

@Serializable
data class Doc(val blocks: List<Block> = emptyList())

@Serializable
enum class FieldType {
    @SerialName("text") TEXT,
    @SerialName("number") NUMBER,
    @SerialName("select") SELECT,
    @SerialName("date") DATE,
    @SerialName("checkbox") CHECKBOX,
    @SerialName("url") URL,
    @SerialName("rating") RATING,
    @SerialName("signature") SIGNATURE;

    /** Anzeigename in der Gerätesprache (strings.xml); gespeichert wird nur der Typ (@SerialName). */
    @get:StringRes
    val labelRes: Int
        get() = when (this) {
            TEXT -> R.string.field_text; NUMBER -> R.string.field_number; SELECT -> R.string.field_select; DATE -> R.string.field_date
            CHECKBOX -> R.string.field_checkbox; URL -> R.string.field_url; RATING -> R.string.field_rating; SIGNATURE -> R.string.field_signature
        }
}

@Serializable
data class FieldOption(val id: String = newId(), val name: String, val color: String = "gray")

@Serializable
data class Field(val id: String = newId(), val name: String, val type: FieldType, val options: List<FieldOption> = emptyList())

@Serializable
data class Row(
    val id: String = newId(),
    val values: Map<String, String> = emptyMap(),
    val notes: String = "",
    val created: String = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString(),
)

@Serializable
data class DatabaseModel(
    val fields: List<Field>,
    val rows: List<Row> = emptyList(),
    val view: String = "table",
    val groupFieldID: String? = null,
    val dateFieldID: String? = null,
    val summary: String = "",
) {
    val titleField: Field get() = fields.first()
    val groupField: Field?
        get() = fields.firstOrNull { it.id == groupFieldID && it.type == FieldType.SELECT }
            ?: fields.firstOrNull { it.type == FieldType.SELECT }
    val dateField: Field?
        get() = fields.firstOrNull { it.id == dateFieldID && it.type == FieldType.DATE }
            ?: fields.firstOrNull { it.type == FieldType.DATE }

    /** Titel eines Eintrags zur Anzeige; leere Titel erscheinen als [untitled] (Text „untitled“ aus strings.xml). */
    fun title(row: Row, untitled: String): String = row.values[titleField.id].orEmpty().ifEmpty { untitled }
    fun option(field: Field, row: Row): FieldOption? = field.options.firstOrNull { it.id == row.values[field.id] }

    fun isDone(row: Row): Boolean {
        val g = groupField
        if (g != null && g.options.isNotEmpty()) return row.values[g.id] == g.options.last().id
        val c = fields.firstOrNull { it.type == FieldType.CHECKBOX } ?: return false
        return row.values[c.id] == "1"
    }

    fun withDone(rowId: String, done: Boolean): DatabaseModel {
        val g = groupField
        val c = fields.firstOrNull { it.type == FieldType.CHECKBOX }
        return copy(rows = rows.map { r ->
            if (r.id != rowId) r
            else if (g != null && g.options.size > 1) r.copy(values = r.values + (g.id to (if (done) g.options.last().id else g.options[g.options.size - 2].id)))
            else if (c != null) r.copy(values = r.values + (c.id to if (done) "1" else "0"))
            else r
        })
    }

    companion object {
        /** Neue, leere Datenbank (Name, Status, Datum); die Namen kommen aus [t] in der Gerätesprache. */
        fun blank(t: DatabaseTemplate = DatabaseTemplate.fallback): DatabaseModel {
            val status = Field(name = t.status, type = FieldType.SELECT, options = listOf(
                FieldOption(name = t.open, color = "gray"), FieldOption(name = t.inProgress, color = "orange"), FieldOption(name = t.done, color = "green")))
            return DatabaseModel(fields = listOf(Field(name = t.name, type = FieldType.TEXT), status, Field(name = t.date, type = FieldType.DATE)))
        }
    }
}

/**
 * Spalten- und Statusnamen einer neuen Datenbank in der Gerätesprache. Gespeichert werden sie wie selbst vergebene
 * Namen; „erledigt“ hängt nur an der Position der Option (letzte), nicht am Namen.
 */
data class DatabaseTemplate(val name: String, val status: String, val open: String, val inProgress: String, val done: String, val date: String) {
    companion object {
        fun from(c: Context) = DatabaseTemplate(
            name = c.getString(R.string.db_template_name), status = c.getString(R.string.db_template_status),
            open = c.getString(R.string.db_template_open), inProgress = c.getString(R.string.db_template_in_progress),
            done = c.getString(R.string.db_template_done), date = c.getString(R.string.db_template_date),
        )

        /** Ersatz, wenn ein Datenbankinhalt nicht lesbar ist (Page.database); das Repository setzt ihn beim Start in der Gerätesprache. */
        @Volatile var fallback = DatabaseTemplate("Name", "Status", "To do", "In progress", "Done", "Date")
    }
}

/** Gespeicherte Werte von Page.space (gemeinsames Format mit den Apple-Apps): nie übersetzen, nur ihre Anzeige. */
object Spaces {
    const val PERSONAL = "Persönlich"
    const val PROJECTS = "Projekte"
    /** Oberste Seite eines Teams (gemeinsamer Bereich mehrerer Projekte, angelegt auf iPhone, iPad oder Mac). */
    const val TEAM = "Team"
    val all = listOf(PERSONAL, PROJECTS)
}

/** Eine Seite, wie sie in CloudKit liegt. Zeiten in Millisekunden. */
@Serializable
data class Page(
    val uid: String = newId(),
    val title: String = "",
    val icon: String = "📄",
    val kind: String = "document",
    val parentID: String? = null,
    val space: String = Spaces.PERSONAL,
    val sortIndex: Double = System.currentTimeMillis() / 1000.0,
    val isFavorite: Boolean = false,
    val isLocked: Boolean = false,
    val isFullWidth: Boolean = false,
    val coverIndex: Int = -1,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val trashedAt: Long? = null,
    val content: String = "",
    /** CloudKit-Bereich: „Ordo“ oder „share-<uid>“. */
    val zoneName: String = "Ordo",
    /** Leer = eigene private Datenbank, sonst Besitzer (geteilte Datenbank). */
    val zoneOwner: String = "",
) {
    val isShared get() = zoneName != "Ordo"
    val isSharedWithMe get() = zoneOwner.isNotEmpty()
    val isTeam get() = space == Spaces.TEAM && parentID == null
    val zoneKey get() = "$zoneOwner/$zoneName"

    val isDatabase get() = kind == "database"
    /** Titel zur Anzeige; leere Titel erscheinen als [untitled] (Text „untitled“ aus strings.xml). */
    fun displayTitle(untitled: String) = title.ifEmpty { untitled }

    val blocks: List<Block>
        get() = runCatching { OrdoJson.decodeFromString(Doc.serializer(), content).blocks }.getOrDefault(emptyList())

    val database: DatabaseModel
        get() = runCatching { OrdoJson.decodeFromString(DatabaseModel.serializer(), content) }.getOrElse { DatabaseModel.blank() }

    fun withBlocks(b: List<Block>) = copy(content = OrdoJson.encodeToString(Doc.serializer(), Doc(b)), updatedAt = System.currentTimeMillis())
    fun withDatabase(db: DatabaseModel) = copy(content = OrdoJson.encodeToString(DatabaseModel.serializer(), db), updatedAt = System.currentTimeMillis())
    fun touched() = copy(updatedAt = System.currentTimeMillis())
}

object Dates {
    private val iso = DateTimeFormatter.ISO_LOCAL_DATE
    fun parse(s: String?): LocalDate? = s?.takeIf { it.isNotEmpty() }?.let { runCatching { LocalDate.parse(it, iso) }.getOrNull() }
    fun format(d: LocalDate): String = d.format(iso)
    /** Kurzes Datum ohne Jahr in der Gerätesprache, z. B. „29. Nov.“ oder „Nov 29“. */
    fun short(s: String?): String = parse(s)?.let { local(it, "MMMd") }.orEmpty()
    /** Wochentag mit Datum, z. B. „Sonntag, 29. November“ oder „Sunday, November 29“. */
    fun long(d: LocalDate): String = local(d, "EEEEMMMMd")
    fun today(): String = format(LocalDate.now())
    fun inDays(n: Long): String = format(LocalDate.now().plusDays(n))

    /** Kalenderdatum nach ICU-Skelett: Reihenfolge, Monatsnamen und Satzzeichen kommen aus der aktuellen Sprache. */
    fun local(d: LocalDate, skeleton: String): String =
        android.icu.text.DateFormat.getInstanceForSkeleton(skeleton, Locale.getDefault())
            .apply { timeZone = android.icu.util.TimeZone.getTimeZone("UTC") }
            .format(Date.from(d.atStartOfDay(ZoneOffset.UTC).toInstant()))

    /** Zeitpunkt nach ICU-Skelett in der Zeitzone des Geräts („j“ = 12/24 Stunden wie in der Sprache üblich). */
    fun local(t: Instant, skeleton: String): String =
        android.icu.text.DateFormat.getInstanceForSkeleton(skeleton, Locale.getDefault()).format(Date.from(t))
}

/** Farbname aus dem gemeinsamen Format → Farbwert. */
fun tagColor(name: String): Long = when (name) {
    "blue" -> 0xFF2563C9; "green" -> 0xFF1F8A4C; "yellow" -> 0xFFB58500; "orange" -> 0xFFC25E12
    "red" -> 0xFFC23A3A; "purple" -> 0xFF7C4DCC; "pink" -> 0xFFC23D82; else -> 0xFF6B7280
}

/** Abzeichnung: „Name|ISO-Zeitpunkt“ – gleiches Format wie auf den Apple-Geräten. */
object Signature {
    fun make(name: String) = "$name|${java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)}"
    fun text(v: String?): String? {
        val parts = v?.split("|", limit = 2) ?: return null
        if (parts.size != 2) return null
        val t = runCatching { Instant.parse(parts[1]) }.getOrNull() ?: return null
        return "${parts[0]} · ${Dates.local(t, "MMMdjm")}"
    }
}

/** Einladungslinks https://ordo.moducura.de/i/<Code>#Name – Code = Base64URL der iCloud-Freigabeadresse. */
object InviteLink {
    fun shareUrl(input: String): String? {
        var s = input.trim()
        if (s.startsWith("https://www.icloud.com/share/")) return s
        s = s.substringBefore("#")
        for (p in listOf("https://ordo.moducura.de/i/", "ordo://invite/", "ordo-invite:")) s = s.removePrefix(p)
        val decoded = runCatching { String(android.util.Base64.decode(s, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)) }.getOrNull()
        return decoded?.takeIf { it.startsWith("https://") }
    }
    /** Einladungslink im Format der Apple-Apps: https://ordo.moducura.de/i/<Base64url der iCloud-Adresse>#<Name>. */
    fun make(shareUrl: String, name: String): String {
        val code = android.util.Base64.encodeToString(shareUrl.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
        return "https://ordo.moducura.de/i/$code#" + android.net.Uri.encode(name)
    }
    fun shortGuid(shareUrl: String) = shareUrl.substringAfter("/share/").substringBefore("#").substringBefore("?")
}
