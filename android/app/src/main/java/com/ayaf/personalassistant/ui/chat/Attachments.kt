package com.ayaf.personalassistant.ui.chat

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.ayaf.personalassistant.network.ProviderModel
import java.io.File
import java.io.InputStream
import java.io.OutputStream

private val textTypes = listOf("text/plain", "text/markdown")
private val imageTypes = mapOf(
    "image/jpeg" to ".jpg", "image/png" to ".png", "image/webp" to ".webp", "image/gif" to ".gif"
)

internal fun ProviderModel.attachmentTypes(): List<String> = when {
    !supportsText -> emptyList()
    supportsImages -> textTypes + imageTypes.keys
    else -> textTypes
}

internal sealed interface Attachment {
    data class Image(val path: String) : Attachment
    data class Document(val name: String, val text: String) : Attachment
}

private fun InputStream.copyBounded(output: OutputStream, limit: Int, message: String) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        total += count
        require(total <= limit) { message }
        output.write(buffer, 0, count)
    }
}

internal fun Context.readAttachment(uri: Uri, model: ProviderModel): Attachment {
    val mime = contentResolver.getType(uri).orEmpty()
    require(mime in model.attachmentTypes()) { "This file type is unavailable for this model." }
    val suffix = imageTypes[mime]
    if (suffix != null) {
        val file = File.createTempFile("chat_", suffix, cacheDir)
        try {
            contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyBounded(it, 8_388_608, "Choose an image up to 8 MiB.") }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            require(bounds.outMimeType == mime && bounds.outWidth > 0 && bounds.outHeight > 0) {
                "Choose a valid image."
            }
            return Attachment.Image(file.path)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }
    val bytes = java.io.ByteArrayOutputStream()
    contentResolver.openInputStream(uri)!!.use {
        it.copyBounded(bytes, 131_072, "Choose a text file up to 128 KiB.")
    }
    val text = try {
        bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw IllegalArgumentException("Choose a UTF-8 text file.")
    }
    require(text.isNotBlank() && '\u0000' !in text) { "Choose a nonempty text file." }
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }
    return Attachment.Document(name?.take(150) ?: "document.txt", text)
}
