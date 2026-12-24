package dev.myair.sessionview

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/** An object of [fields] in order; a null value is written as `null`. */
internal fun json(vararg fields: Pair<String, Any?>) = JsonObject().apply {
    for ((name, value) in fields) add(
        name,
        when (value) {
            null -> JsonNull.INSTANCE
            is JsonElement -> value
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            else -> error("no JSON for ${value.javaClass} in $name")
        },
    )
}

internal fun JsonObject.string(name: String): String? = this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

internal fun JsonObject.required(name: String): String = checkNotNull(string(name)) { "no $name in ${toString().take(300)}" }

internal fun JsonObject.obj(name: String): JsonObject? = this[name]?.takeIf { it.isJsonObject }?.asJsonObject

/** The objects of the array [name]; none when it is missing. */
internal fun JsonObject.objects(name: String): List<JsonObject> =
    this[name]?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }?.map { it.asJsonObject }.orEmpty()

internal fun JsonObject.flag(name: String): Boolean = this[name]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean == true
