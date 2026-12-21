package com.cydoniancitizen.bingee.data.tmdb

import java.time.LocalDate
import java.time.format.DateTimeParseException

internal fun String?.normalizedOptional(): String? = this?.trim()?.takeIf(String::isNotEmpty)

internal fun parseTmdbDate(value: String?): LocalDate? = try {
    value.normalizedOptional()?.let(LocalDate::parse)
} catch (_: DateTimeParseException) {
    null
}

internal fun preferredTmdbTitle(localized: String?, original: String?): String? =
    localized.normalizedOptional() ?: original.normalizedOptional()

internal fun distinctOriginalTitle(title: String, original: String?): String? =
    original.normalizedOptional()?.takeUnless { it.equals(title, ignoreCase = true) }
