package com.ayaf.personalassistant.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import com.ayaf.personalassistant.memory.DeviceAssistant
import com.ayaf.personalassistant.network.ProviderModel
import java.io.File
import java.io.InputStream
import java.io.OutputStream

private val textTypes = listOf("text/plain", "text/markdown")
private val imageTypes = setOf("image/jpeg", "image/png", "image/webp", "image/gif")

internal fun ProviderModel.attachmentTypes(): List<String> = when {
    !supportsText -> emptyList()
    supportsImages -> textTypes + imageTypes
    else -> textTypes
}

internal const val MAX_IMAGES = 8
internal const val MAX_IMAGE_BATCH_BYTES = 32L * 1024 * 1024

internal fun checkImageBatch(count: Int, bytes: Long) {
    require(count <= MAX_IMAGES) { "Choose up to $MAX_IMAGES images per message." }
    require(bytes <= MAX_IMAGE_BATCH_BYTES) { "Choose images up to 32 MiB in total." }
}

internal sealed interface Attachment {
    class Image(val file: File, val preview: Bitmap) : Attachment {
        val bytes = file.length()
    }
    data class Document(val name: String, val text: String) : Attachment
}

internal fun InputStream.copyBounded(output: OutputStream, limit: Int, message: String) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (count == 0) throw java.io.IOException()
        total += count
        require(total <= limit) { message }
        output.write(buffer, 0, count)
    }
}

internal fun Context.readAttachment(uri: Uri, model: ProviderModel): Attachment {
    val mime = contentResolver.getType(uri).orEmpty()
    require(mime in model.attachmentTypes()) { "This file type is unavailable for this model." }
    val input = contentResolver.openInputStream(uri) ?: throw java.io.IOException()
    if (mime in imageTypes) {
        return input.use { readImageAttachment(it, mime) }
    }
    val bytes = java.io.ByteArrayOutputStream()
    input.use {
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

/** Only publish a selection once its preview is usable. The original stays private until send. */
internal fun readImageAttachment(input: InputStream, mime: String): Attachment.Image {
    require(mime in imageTypes) { "Choose a JPEG, PNG, WebP or GIF image." }
    val file = DeviceAssistant.newChatImage()
    var ready = false
    try {
        file.outputStream().use { input.copyBounded(it, 8 * 1024 * 1024, "Choose an image up to 8 MiB.") }
        val image = Attachment.Image(file, decodeImagePreview(file, mime))
        ready = true
        return image
    } finally {
        if (!ready) file.delete()
    }
}
