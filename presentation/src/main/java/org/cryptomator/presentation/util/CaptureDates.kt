package org.cryptomator.presentation.util

import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Personal build: the moment an EXIF date like `2026:12:03 14:15:02` stands for, read with [offset] (`+01:00`) when the
 * file records one, else in [defaultZone], the phone's, since cameras write local time. Null if [value] is missing,
 * zeroed or not an EXIF date.
 */
fun parseExifCaptureDate(value: String?, offset: String?, defaultZone: TimeZone = TimeZone.getDefault()): Date? {
	val text = value?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("0000") } ?: return null
	val zone = offset?.trim()?.takeIf { it.matches(Regex("[+-]\\d{2}:\\d{2}")) }?.let { TimeZone.getTimeZone("GMT$it") } ?: defaultZone
	val format = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).apply {
		isLenient = false
		timeZone = zone
	}
	return try {
		format.parse(text)
	} catch (e: ParseException) {
		null
	}
}

/**
 * Personal build: when the photo or video at [uri] was taken, or null if unknown or not media: MediaStore's
 * `datetaken` column (also served by the system photo picker), else for images the EXIF original date.
 */
fun personalMediaCaptureDate(context: android.content.Context, uri: android.net.Uri): Date? {
	val resolver = context.contentResolver
	val isContent = uri.scheme == android.content.ContentResolver.SCHEME_CONTENT
	if (!isContent && uri.scheme != android.content.ContentResolver.SCHEME_FILE) {
		return null
	}
	try {
		if (isContent) {
			resolver.query(uri, null, null, null, null)?.use { cursor ->
				val column = cursor.getColumnIndex("datetaken")
				if (column != -1 && cursor.moveToFirst() && !cursor.isNull(column)) {
					val taken = cursor.getLong(column)
					if (taken > 0) {
						return Date(taken)
					}
				}
			}
		}
		val name = (if (isContent) ContentResolverUtil(context).fileName(uri) else uri.lastPathSegment)?.lowercase() ?: ""
		val mimeType = if (isContent) resolver.getType(uri) else null
		val looksLikeImage = mimeType?.startsWith("image/") ?: name.matches(Regex(".*\\.(jpe?g|heic|heif|png|webp|dng)$"))
		if (!looksLikeImage) {
			return null
		}
		val stream = (if (isContent) resolver.openInputStream(uri) else uri.path?.let { java.io.File(it).inputStream() }) ?: return null
		return stream.use { input ->
			val exif = android.media.ExifInterface(input)
			parseExifCaptureDate(exif.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL), exif.getAttribute(android.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
				?: parseExifCaptureDate(exif.getAttribute(android.media.ExifInterface.TAG_DATETIME_DIGITIZED), exif.getAttribute(android.media.ExifInterface.TAG_OFFSET_TIME_DIGITIZED))
		}
	} catch (e: Exception) {
		timber.log.Timber.tag("CaptureDates").w(e, "No capture date for %s", uri)
		return null
	}
}
