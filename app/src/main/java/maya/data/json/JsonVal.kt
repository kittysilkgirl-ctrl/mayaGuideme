package maya.data.json

/**
 * Pure-Kotlin JSON value tree used across JVM unit tests and Android runtime without
 * relying on stubbed `org.json` classes in `android.jar`.
 */
sealed interface JsonVal {
    data class Obj(val entries: Map<String, JsonVal>) : JsonVal
    data class Arr(val items: List<JsonVal>) : JsonVal
    data class Str(val value: String) : JsonVal
    data class Num(val raw: String) : JsonVal
    data class Bool(val value: Boolean) : JsonVal
    data object Null : JsonVal
}

/**
 * Safe key lookup on a [JsonVal.Obj], returning `null` for non-objects or missing keys.
 */
internal operator fun JsonVal?.get(key: String): JsonVal? =
    (this as? JsonVal.Obj)?.entries?.get(key)

/**
 * Returns items when this value is a [JsonVal.Arr], or `null` otherwise.
 */
internal fun JsonVal?.asArr(): List<JsonVal>? =
    (this as? JsonVal.Arr)?.items

/**
 * Returns the string payload when this value is a [JsonVal.Str], or `null` otherwise.
 */
internal fun JsonVal?.asString(): String? =
    (this as? JsonVal.Str)?.value

/**
 * Parses a [JsonVal.Num] (or numeric [JsonVal.Str]) as a finite [Double], returning `null` on failure.
 */
internal fun JsonVal?.asDouble(): Double? {
    val parsed = when (this) {
        is JsonVal.Num -> raw.toDoubleOrNull()
        is JsonVal.Str -> value.toDoubleOrNull()
        else -> null
    }
    return parsed?.takeIf { it.isFinite() }
}

/**
 * Returns the boolean payload when this value is a [JsonVal.Bool], or `null` otherwise.
 */
internal fun JsonVal?.asBoolean(): Boolean? =
    (this as? JsonVal.Bool)?.value
