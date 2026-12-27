package ru.hse.logs

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

sealed interface FieldValue {
    data class Text(val value: String) : FieldValue
    data class Number(val value: Double) : FieldValue
    data class Logical(val value: Boolean) : FieldValue
    data object Null : FieldValue
}

class Record internal constructor(
    val source: String,
    val number: Long,
    val line: Long?,
    private val fields: Map<String, FieldValue>,
) {
    operator fun get(name: String): FieldValue = fields[name] ?: FieldValue.Null

    fun string(name: String): String = stringOrNull(name) ?: wrongType(name, "строка")
    fun number(name: String): Double = numberOrNull(name) ?: wrongType(name, "число")
    fun boolean(name: String): Boolean = booleanOrNull(name) ?: wrongType(name, "логическое значение")

    fun stringOrNull(name: String): String? = when (val value = this[name]) {
        is FieldValue.Text -> value.value
        FieldValue.Null -> null
        else -> wrongType(name, "строка")
    }

    fun numberOrNull(name: String): Double? = when (val value = this[name]) {
        is FieldValue.Number -> value.value
        FieldValue.Null -> null
        else -> wrongType(name, "число")
    }

    fun booleanOrNull(name: String): Boolean? = when (val value = this[name]) {
        is FieldValue.Logical -> value.value
        FieldValue.Null -> null
        else -> wrongType(name, "логическое значение")
    }

    internal fun location(): String {
        val location = "Источник '$source', запись $number"
        return if (line == null) location else "$location, строка $line"
    }

    private fun wrongType(name: String, expected: String): Nothing {
        val actual = when (this[name]) {
            is FieldValue.Text -> "строка"
            is FieldValue.Number -> "число"
            is FieldValue.Logical -> "логическое значение"
            FieldValue.Null -> "null"
        }
        throw IllegalArgumentException("Поле '$name': ожидается $expected, получено $actual")
    }
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

internal fun parseFields(obj: JsonObject): Map<String, FieldValue> = obj.mapValues { (name, value) ->
    require(value is JsonPrimitive) { "Поле '$name' содержит объект или массив" }
    when {
        value == JsonNull -> FieldValue.Null
        value.isString -> FieldValue.Text(value.content)
        else -> value.content.toBooleanStrictOrNull()?.let(FieldValue::Logical)
            ?: value.doubleOrNull?.takeIf { jsonNumber.matches(value.content) }?.let(FieldValue::Number)
            ?: throw IllegalArgumentException("Недопустимое значение поля '$name'")
    }
}

internal fun fieldText(value: Any?): String = when (value) {
    is FieldValue.Text -> value.value
    is FieldValue.Number -> value.value.toString()
    is FieldValue.Logical -> value.value.toString()
    FieldValue.Null, null -> "null"
    else -> value.toString()
}

internal fun tsv(vararg fields: Any?): String =
    fields.joinToString("\t", postfix = "\n") { field ->
        fieldText(field).replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
    }
