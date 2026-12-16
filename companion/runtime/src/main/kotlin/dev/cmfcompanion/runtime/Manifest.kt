package dev.cmfcompanion.runtime

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** Button names an app may describe in `manifest.buttons` (web/src/lib/apps/manifest.ts). */
val BUTTONS = setOf("play", "pause", "next", "prev", "vol_up", "vol_down", "find_phone")

/**
 * `list` is our extension: a text with one item per line that the phone edits as a list (add,
 * rename, delete, reorder). With `select: '<key>'` the phone also marks one item as current and
 * saves its index in that other (number) setting, which the form then hides. The phone also
 * writes the index to the app's storage under the same key, so the app can change it too
 * (e.g. with buttons) and both sides show the same current item.
 */
enum class SettingType { TEXT, NUMBER, TEXTAREA, BOOLEAN, COLOR, LIST }

data class SettingSpec(
    val key: String,
    val label: String,
    val type: SettingType,
    val default: JsonElement?,
    val help: String?,
    val select: String? = null,
)

/**
 * `records` is our extension: an array the app keeps in `watch.storage[key]` that the phone
 * lists (newest first) and lets the user delete item by item. [title] is a field name; each
 * [detail] entry is a field name or a template like "{pressure_hpa} hPa" (left out when a field
 * is missing). [labels] rename values ("major" → "ventana mayor"; "" hides them).
 */
data class RecordSpec(
    val key: String,
    val label: String,
    val title: String,
    val detail: List<String>,
    val labels: Map<String, String> = emptyMap(),
) {
    /** Title and detail line of one item. */
    fun describe(item: JsonObject): Pair<String, String> {
        fun value(field: String): String? {
            val p = item[field] as? JsonPrimitive ?: return null
            val raw = p.contentOrNull ?: return null
            labels[raw]?.let { return it.ifEmpty { null } }
            ISO_DATE.find(raw)?.let { m -> return "${m.groupValues[3]}/${m.groupValues[2]} ${m.groupValues[4]}:${m.groupValues[5]}" }
            return raw
        }
        val parts = detail.mapNotNull { d ->
            if ('{' !in d) value(d)
            else {
                var missing = false
                val out = FIELD.replace(d) { m -> value(m.groupValues[1]) ?: run { missing = true; "" } }
                out.takeUnless { missing }
            }
        }
        return (value(title) ?: "—") to parts.joinToString(" · ")
    }

    private companion object {
        val FIELD = Regex("""\{([A-Za-z0-9_]+)\}""")
        val ISO_DATE = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})""")
    }
}

/**
 * `export const manifest` of a cmfkit app. `tickSeconds` is null when ticks are off; an absent
 * `tickInterval` means 1 s, as in the web worker.
 */
data class AppManifest(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String?,
    val icon: String?,
    val tickSeconds: Double?,
    val buttons: Map<String, String>,
    val settings: List<SettingSpec>,
    val permissions: Set<String>,
    val tags: List<String>,
    /** The manifest as JSON, to cache it without loading the app again. */
    val raw: String,
    val records: List<RecordSpec> = emptyList(),
) {
    /** Values for `watch.settings`: the saved value of each declared key, else its default. */
    fun resolveSettings(saved: Map<String, JsonElement>): JsonObject = JsonObject(
        settings.associate { s -> s.key to (saved[s.key]?.takeIf { it !is JsonNull } ?: defaultOf(s)) },
    )

    companion object {
        private val ID = Regex("^[a-z0-9][a-z0-9-]{1,39}$")
        private val SEMVER = Regex("^\\d+\\.\\d+\\.\\d+([-+].*)?$")
        const val MIN_TICK_SECONDS = 0.25
        /** `network`: fetch; `location`: watch.location(). */
        val PERMISSIONS = setOf("network", "location")
        const val MAX_SOURCE_BYTES = 512 * 1024

        fun defaultOf(s: SettingSpec): JsonElement = s.default?.takeIf { it !is JsonNull } ?: when (s.type) {
            SettingType.NUMBER -> JsonPrimitive(0)
            SettingType.BOOLEAN -> JsonPrimitive(false)
            SettingType.COLOR -> JsonPrimitive("#ffffff")
            else -> JsonPrimitive("")
        }

        /** Parses and validates the manifest JSON; throws [ManifestException] listing every problem. */
        fun parse(json: String): AppManifest {
            val root = try {
                Json.parseToJsonElement(json)
            } catch (e: Exception) {
                throw ManifestException(listOf("manifest is not valid JSON: ${e.message}"))
            }
            if (root !is JsonObject) throw ManifestException(listOf("the app must `export const manifest = {...}`"))
            val errors = mutableListOf<String>()
            fun text(key: String, required: Boolean): String? {
                val v = root[key]
                val s = (v as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (s.isNullOrBlank()) {
                    if (required) errors += "manifest.$key is required"
                    return null
                }
                return s
            }
            val id = text("id", true)
            if (id != null && !ID.matches(id)) errors += "manifest.id must match ${ID.pattern}"
            val name = text("name", true)
            val version = text("version", true)
            if (version != null && !SEMVER.matches(version)) errors += "manifest.version must be semver (1.2.3)"
            val description = text("description", true)

            val tick: Double? = when (val t = root["tickInterval"]) {
                null -> 1.0
                is JsonNull -> null
                is JsonPrimitive -> t.doubleOrNull?.let { if (it <= 0.0) null else maxOf(it, MIN_TICK_SECONDS) }
                    ?: run { errors += "manifest.tickInterval must be a number or null"; null }
                else -> { errors += "manifest.tickInterval must be a number or null"; null }
            }

            val buttons = (root["buttons"] as? JsonObject)?.mapNotNull { (k, v) ->
                if (k !in BUTTONS) { errors += "manifest.buttons.$k is not a button"; null }
                else k to ((v as? JsonPrimitive)?.contentOrNull ?: "")
            }?.toMap() ?: emptyMap()

            val settings = parseSettings(root["settings"] as? JsonArray, "manifest", errors)

            val permissions = (root["permissions"] as? JsonArray)?.mapNotNull {
                val p = (it as? JsonPrimitive)?.contentOrNull
                if (p !in PERMISSIONS) { errors += "manifest.permissions: unknown permission $p"; null } else p
            }?.toSet() ?: emptySet()
            val tags = (root["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()

            val records = (root["records"] as? JsonArray)?.mapIndexedNotNull { i, el ->
                val o = el as? JsonObject
                fun str(k: String) = (o?.get(k) as? JsonPrimitive)?.contentOrNull
                val key = str("key")
                val title = str("title")
                if (key.isNullOrBlank() || title.isNullOrBlank()) {
                    errors += "manifest.records[$i] needs key and title"; null
                } else {
                    RecordSpec(
                        key, str("label") ?: key, title,
                        (o?.get("detail") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
                        (o?.get("labels") as? JsonObject)?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap()
                            ?: emptyMap(),
                    )
                }
            } ?: emptyList()

            if (errors.isNotEmpty()) throw ManifestException(errors)
            return AppManifest(
                id = id!!, name = name!!, version = version!!, description = description!!,
                author = text("author", false), icon = text("icon", false), tickSeconds = tick,
                buttons = buttons, settings = settings, permissions = permissions, tags = tags, raw = json,
                records = records,
            )
        }

        /** Reads a boolean setting the way JS truthiness would. */
        fun truthy(v: JsonElement?): Boolean {
            val p = v as? JsonPrimitive ?: return false
            return p.booleanOrNull ?: p.doubleOrNull?.let { it != 0.0 } ?: p.content.isNotEmpty()
        }
    }
}

class ManifestException(val problems: List<String>) : Exception(problems.joinToString("; "))

/** The settings array shared by app and face manifests. */
internal fun parseSettings(arr: JsonArray?, prefix: String, errors: MutableList<String>): List<SettingSpec> {
    val settings = mutableListOf<SettingSpec>()
    arr?.forEachIndexed { i, el ->
        val o = el as? JsonObject
        val key = (o?.get("key") as? JsonPrimitive)?.contentOrNull
        val type = (o?.get("type") as? JsonPrimitive)?.contentOrNull?.let { t ->
            SettingType.entries.firstOrNull { it.name.equals(t, ignoreCase = true) }
        }
        if (o == null || key.isNullOrBlank() || type == null) {
            errors += "$prefix.settings[$i] needs key and type (text|number|textarea|boolean|color|list)"
        } else {
            settings += SettingSpec(
                key = key,
                label = (o["label"] as? JsonPrimitive)?.contentOrNull ?: key,
                type = type,
                default = o["default"],
                help = (o["help"] as? JsonPrimitive)?.contentOrNull,
                select = if (type == SettingType.LIST) (o["select"] as? JsonPrimitive)?.contentOrNull else null,
            )
        }
    }
    settings.filter { it.select != null }.forEach { l ->
        if (settings.none { it.key == l.select && it.type == SettingType.NUMBER }) {
            errors += "$prefix.settings: ${l.key}.select must name a number setting (${l.select})"
        }
    }
    return settings
}
