package com.harkphone.app

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * File aana-jaana sabse tez raaste se: R2 + signed URL, 8MB tukde,
 * 4 parallel, har tukde ka sha256 parkha jata hai, atke tukde dobara
 * koshish karte hain. Relay/DO beech me nahi — phone seedha R2 se
 * chadhata/utaarta hai. Phone ko admin token kabhi nahi milta, sirf
 * seemit samay ke signed URL milte hain (command args me).
 *
 * Commands (CommandHandler se):
 *  media_list    taaza photo/video ki suchi (id, naam, aakar, tareekh)
 *  file_info     media id ya path ki jaankari (naam, aakar, mime)
 *  file_download R2 se Downloads me (async job, MediaStore + media scan)
 *  file_upload   phone se R2 par (async job; path guard ke saath)
 *  file_status   job ki haalat/pragati
 *
 * Download/upload async job hain taaki relay command timeout (120s tak)
 * badi file par na mare — helper file_status se pragati dekhta hai.
 */
object FileTransfer {

    private const val CHUNK_SIZE = 8 * 1024 * 1024
    private const val PARALLEL = 4
    private const val MAX_JOBS_KEPT = 20

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private val jobExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "harkphone-file-job").apply { isDaemon = true }
    }
    // Saare job milakar ek samay par 4 tukde hi chalein (battery/network).
    private val chunkExecutor = Executors.newFixedThreadPool(PARALLEL) { runnable ->
        Thread(runnable, "harkphone-file-chunk").apply { isDaemon = true }
    }

    private class Job(
        val id: String,
        val kind: String,
        val filename: String,
        @Volatile var total: Long
    ) {
        @Volatile var state: String = "running" // running | done | error
        @Volatile var error: String? = null
        @Volatile var result: JSONObject? = null
        val bytesDone = AtomicLong(0)
        val startedAt: Long = System.currentTimeMillis()

        fun toJson(): JSONObject {
            val json = JSONObject()
                .put("job_id", id)
                .put("kind", kind)
                .put("state", state)
                .put("filename", filename)
                .put("bytes_done", bytesDone.get())
                .put("total", total)
                .put("started_at", Instant.ofEpochMilli(startedAt).toString())
            if (error != null) json.put("error", error)
            if (result != null) json.put("result", result)
            return json
        }
    }

    private val jobs = ConcurrentHashMap<String, Job>()

    private fun newJob(kind: String, filename: String, total: Long): Job {
        val job = Job(UUID.randomUUID().toString().take(8), kind, filename, total)
        jobs[job.id] = job
        // Purane khatm job saaf rakho, suchi phoolne na paye.
        val finished = jobs.values.filter { it.state != "running" }
            .sortedBy { it.startedAt }
        if (finished.size > MAX_JOBS_KEPT) {
            for (old in finished.take(finished.size - MAX_JOBS_KEPT)) {
                jobs.remove(old.id)
            }
        }
        return job
    }

    fun status(args: JSONObject): JSONObject {
        val jobId = args.optString("job_id").trim()
        if (jobId.isNotEmpty()) {
            val job = jobs[jobId]
                ?: throw CommandException(
                    "Aisa file job nahi hai: $jobId (app band hua ho to job gaya)"
                )
            return job.toJson()
        }
        val list = JSONArray()
        for (job in jobs.values.sortedByDescending { it.startedAt }) {
            list.put(job.toJson())
        }
        return JSONObject().put("jobs", list)
    }

    // ------------------------------------------------------------- permission

    fun hasMediaPermission(ctx: Context, kind: String): Boolean {
        val permission = when {
            Build.VERSION.SDK_INT >= 33 && kind == "image" ->
                Manifest.permission.READ_MEDIA_IMAGES
            Build.VERSION.SDK_INT >= 33 ->
                Manifest.permission.READ_MEDIA_VIDEO
            else -> Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun requireMediaPermission(ctx: Context, kind: String) {
        if (!hasMediaPermission(ctx, kind)) {
            throw CommandException(
                "Media permission nahi hai. Phone par HarkPhone kholo, " +
                    "Setup Health me \"Photo/video padhna\" chalu karo."
            )
        }
    }

    // ------------------------------------------------------------- media_list

    fun mediaList(ctx: Context, args: JSONObject): JSONObject {
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val type = args.optString("type", "all").lowercase()
        val kinds = when (type) {
            "image", "images", "photo", "photos" -> listOf("image")
            "video", "videos" -> listOf("video")
            else -> listOf("image", "video")
        }
        val granted = kinds.filter { hasMediaPermission(ctx, it) }
        if (granted.isEmpty()) {
            requireMediaPermission(ctx, kinds.first())
        }
        val items = mutableListOf<JSONObject>()
        for (kind in granted) {
            items += queryMedia(ctx, kind, limit)
        }
        items.sortByDescending { it.optLong("date_added_epoch") }
        val out = JSONArray()
        for (item in items.take(limit)) {
            item.remove("date_added_epoch")
            out.put(item)
        }
        return JSONObject()
            .put("count", out.length())
            .put("items", out)
            .put(
                "permission",
                JSONObject()
                    .put("images", hasMediaPermission(ctx, "image"))
                    .put("videos", hasMediaPermission(ctx, "video"))
            )
    }

    private fun queryMedia(ctx: Context, kind: String, limit: Int): List<JSONObject> {
        val collection = if (kind == "image") {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT
        )
        val out = mutableListOf<JSONObject>()
        try {
            ctx.contentResolver.query(
                collection, projection, null, null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol =
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                val dateCol =
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                val mimeCol =
                    cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
                val widthCol = cursor.getColumnIndex(MediaStore.MediaColumns.WIDTH)
                val heightCol = cursor.getColumnIndex(MediaStore.MediaColumns.HEIGHT)
                while (cursor.moveToNext() && out.size < limit) {
                    val dateAdded = cursor.getLong(dateCol)
                    val item = JSONObject()
                        .put("id", cursor.getLong(idCol))
                        .put("kind", kind)
                        .put("name", cursor.getString(nameCol) ?: "")
                        .put("size", cursor.getLong(sizeCol))
                        .put("date_added", Instant.ofEpochSecond(dateAdded).toString())
                        .put("date_added_epoch", dateAdded)
                        .put("mime_type", cursor.getString(mimeCol) ?: "")
                    if (widthCol >= 0 && !cursor.isNull(widthCol)) {
                        item.put("width", cursor.getInt(widthCol))
                    }
                    if (heightCol >= 0 && !cursor.isNull(heightCol)) {
                        item.put("height", cursor.getInt(heightCol))
                    }
                    out.add(item)
                }
            }
        } catch (e: SecurityException) {
            requireMediaPermission(ctx, kind)
        }
        return out
    }

    // ------------------------------------------------- source (media id / path)

    private class Source(
        val filename: String,
        val size: Long,
        val contentType: String,
        val channel: FileChannel,
        val closer: () -> Unit
    ) {
        fun readChunk(offset: Long, length: Int): ByteArray {
            val buffer = ByteBuffer.allocate(length)
            var position = offset
            while (buffer.hasRemaining()) {
                val read = channel.read(buffer, position)
                if (read < 0) break
                position += read
            }
            return buffer.array().copyOf(buffer.position())
        }
    }

    private fun mediaUri(ctx: Context, args: JSONObject): Pair<Uri, String>? {
        if (!args.has("media_id") || args.isNull("media_id")) return null
        val id = args.optLong("media_id", -1)
        if (id < 0) throw CommandException("media_id theek nahi hai.")
        val kind = args.optString("media_kind").lowercase()
        val kinds = when (kind) {
            "image" -> listOf("image")
            "video" -> listOf("video")
            else -> listOf("image", "video")
        }
        for (k in kinds) {
            requireMediaPermission(ctx, k)
            val collection = if (k == "image") {
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            val uri = ContentUris.withAppendedId(collection, id)
            val exists = try {
                ctx.contentResolver.query(
                    uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null
                )?.use { it.moveToFirst() } ?: false
            } catch (e: Exception) {
                false
            }
            if (exists) return uri to k
        }
        throw CommandException(
            "Media id $id nahi mila — `media` command se taazi suchi lo."
        )
    }

    /** Path guard: sirf aam media/Downloads jagah, app ke niji folder nahi. */
    private fun guardedFile(ctx: Context, rawPath: String): File {
        val file = File(rawPath).canonicalFile
        val path = file.path
        if (path.contains("/Android/data/") || path.contains("/Android/obb/") ||
            path.contains("/${ctx.packageName}/")
        ) {
            throw CommandException(
                "Mana hai: app ke niji folder se file nahi jayegi ($rawPath)."
            )
        }
        val roots = mutableListOf<File>()
        for (type in listOf(
            Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_DCIM,
            Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_MOVIES,
            Environment.DIRECTORY_DOCUMENTS, Environment.DIRECTORY_MUSIC
        )) {
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(type)
                ?.let { roots.add(it.canonicalFile) }
        }
        @Suppress("DEPRECATION")
        val externalRoot = Environment.getExternalStorageDirectory()?.canonicalFile
        if (externalRoot != null) {
            for (name in listOf("Download", "Downloads", "DCIM", "Pictures",
                "Movies", "Documents", "Music")) {
                roots.add(File(externalRoot, name).canonicalFile)
            }
        }
        val allowed = roots.any { root ->
            path == root.path || path.startsWith(root.path + File.separator)
        }
        if (!allowed) {
            throw CommandException(
                "Mana hai: sirf Downloads/DCIM/Pictures/Movies/Documents/Music " +
                    "se file jayegi, ye path nahi chalega: $rawPath"
            )
        }
        if (!file.isFile) {
            throw CommandException("File nahi mili: $rawPath")
        }
        return file
    }

    private fun mimeFor(filename: String, fallback: String?): String {
        if (!fallback.isNullOrBlank() && fallback != "application/octet-stream") {
            return fallback
        }
        val ext = filename.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: fallback ?: "application/octet-stream"
    }

    private fun sourceMeta(ctx: Context, args: JSONObject): JSONObject {
        val media = mediaUri(ctx, args)
        if (media != null) {
            val (uri, kind) = media
            var name = ""
            var size = -1L
            var mime = ""
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE
                ),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    name = cursor.getString(0) ?: ""
                    size = cursor.getLong(1)
                    mime = cursor.getString(2) ?: ""
                }
            }
            if (size < 0) {
                // Kuch media me SIZE khali rehta hai; descriptor se naapo.
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    size = pfd.statSize
                }
            }
            if (name.isBlank()) name = "media-${args.optLong("media_id")}"
            return JSONObject()
                .put("filename", name)
                .put("size", size)
                .put("content_type", mimeFor(name, mime))
                .put("kind", kind)
        }
        val rawPath = args.optString("path").trim()
        if (rawPath.isEmpty()) {
            throw CommandException("media_id ya path chahiye.")
        }
        val file = guardedFile(ctx, rawPath)
        return JSONObject()
            .put("filename", file.name)
            .put("size", file.length())
            .put("content_type", mimeFor(file.name, null))
            .put("path", file.path)
    }

    fun fileInfo(ctx: Context, args: JSONObject): JSONObject = sourceMeta(ctx, args)

    private fun openSource(ctx: Context, args: JSONObject, meta: JSONObject): Source {
        val media = mediaUri(ctx, args)
        if (media != null) {
            val pfd: ParcelFileDescriptor =
                ctx.contentResolver.openFileDescriptor(media.first, "r")
                    ?: throw CommandException("Media file khuli nahi.")
            val channel = FileInputStream(pfd.fileDescriptor).channel
            return Source(
                meta.optString("filename"), meta.optLong("size"),
                meta.optString("content_type"), channel
            ) {
                try { channel.close() } catch (e: Exception) { /* band hai */ }
                try { pfd.close() } catch (e: Exception) { /* band hai */ }
            }
        }
        val file = guardedFile(ctx, args.optString("path"))
        val raf = RandomAccessFile(file, "r")
        return Source(
            meta.optString("filename"), meta.optLong("size"),
            meta.optString("content_type"), raf.channel
        ) {
            try { raf.close() } catch (e: Exception) { /* band hai */ }
        }
    }

    // ------------------------------------------------------------- HTTP tukde

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun <T> withRetries(label: String, block: () -> T): T {
        var last: Exception? = null
        for (attempt in 0 until 3) {
            try {
                return block()
            } catch (e: Exception) {
                last = e
                if (attempt < 2) Thread.sleep(1000L shl attempt)
            }
        }
        throw CommandException("$label fail ho gaya (3 koshish): ${last?.message}")
    }

    private fun httpGetBytes(url: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw CommandException("R2 se jawab HTTP ${response.code} aaya")
            }
            return response.body?.bytes()
                ?: throw CommandException("R2 se khali jawab aaya")
        }
    }

    private fun httpPutBytes(url: String, bytes: ByteArray) {
        val body = bytes.toRequestBody("application/octet-stream".toMediaType())
        val request = Request.Builder().url(url).put(body).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw CommandException("R2 par chadhai HTTP ${response.code} par ruki")
            }
            response.body?.bytes()
        }
    }

    private fun chunkLength(size: Long, chunks: Int, index: Int, chunkSize: Int): Int =
        if (index < chunks - 1) chunkSize
        else (size - chunkSize.toLong() * (chunks - 1)).toInt()

    // ------------------------------------------------------------- download

    fun startDownload(ctx: Context, args: JSONObject): JSONObject {
        val manifestUrl = args.optString("manifest_url").trim()
        val urlTemplate = args.optString("url_template").trim()
        if (manifestUrl.isEmpty() || !urlTemplate.contains("{index}")) {
            throw CommandException("file_download ke liye manifest_url aur url_template chahiye.")
        }
        val filename = args.optString("filename", "file")
        val job = newJob("download", filename, args.optLong("size", 0))
        val appCtx = ctx.applicationContext
        jobExecutor.execute {
            try {
                val manifest = JSONObject(
                    String(withRetries("manifest lena") { httpGetBytes(manifestUrl) },
                        Charsets.UTF_8)
                ).optJSONObject("manifest")
                    ?: throw CommandException("Manifest theek nahi aaya.")
                downloadToDownloads(appCtx, job, manifest, urlTemplate)
                job.state = "done"
            } catch (e: Exception) {
                job.state = "error"
                job.error = e.message ?: e.javaClass.simpleName
            }
        }
        return JSONObject()
            .put("job_id", job.id)
            .put("state", "running")
            .put("note", "Pragati file_status se dekho; file Downloads me jayegi.")
    }

    private fun downloadToDownloads(
        ctx: Context,
        job: Job,
        manifest: JSONObject,
        urlTemplate: String
    ) {
        val size = manifest.optLong("size")
        val chunks = manifest.optInt("chunks")
        val chunkSize = manifest.optInt("chunk_size", CHUNK_SIZE)
        val rawName = manifest.optString("filename", job.filename)
        val filename = rawName.substringAfterLast('/').substringAfterLast('\\')
            .ifBlank { "file" }
        val contentType = mimeFor(filename, manifest.optString("content_type"))
        val chunkSha = manifest.optJSONArray("chunk_sha256")
        job.total = size

        val tmp = File(ctx.cacheDir, "harkphone-${job.id}.tmp")
        val raf = RandomAccessFile(tmp, "rw")
        try {
            raf.setLength(size)
            val channel = raf.channel
            val futures = (0 until chunks).map { index ->
                chunkExecutor.submit<Unit> {
                    val length = chunkLength(size, chunks, index, chunkSize)
                    val url = urlTemplate.replace("{index}", index.toString())
                    val bytes = withRetries("tukda $index utaarna") {
                        httpGetBytes(url)
                    }
                    if (bytes.size != length) {
                        throw CommandException(
                            "tukda $index: $length byte chahiye, ${bytes.size} mile"
                        )
                    }
                    val expectedSha =
                        if (chunkSha != null && !chunkSha.isNull(index)) {
                            chunkSha.optString(index).takeIf { it.isNotEmpty() }
                        } else {
                            null
                        }
                    if (expectedSha != null && sha256Hex(bytes) != expectedSha) {
                        throw CommandException(
                            "tukda $index ka sha256 nahi mila — file bigdi hai"
                        )
                    }
                    // Positional write aadha bhi ho sakta hai; poora likho.
                    val buffer = ByteBuffer.wrap(bytes)
                    var position = index.toLong() * chunkSize
                    while (buffer.hasRemaining()) {
                        position += channel.write(buffer, position)
                    }
                    job.bytesDone.addAndGet(length.toLong())
                }
            }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: Exception) {
                    throw CommandException(
                        e.cause?.message ?: e.message ?: "utrai fail ho gayi"
                    )
                }
            }
            channel.force(true)
        } finally {
            try { raf.close() } catch (e: Exception) { /* band hai */ }
        }

        // Downloads me MediaStore se (Android 10+ bina permission), phir
        // media scan taaki photo/video gallery me dikhe.
        val savedName = saveToDownloads(ctx, tmp, filename, contentType)
        tmp.delete()
        @Suppress("DEPRECATION")
        val downloadsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (downloadsDir != null &&
            (contentType.startsWith("image/") || contentType.startsWith("video/"))
        ) {
            MediaScannerConnection.scanFile(
                ctx,
                arrayOf(File(downloadsDir, savedName).path),
                arrayOf(contentType),
                null
            )
        }
        job.result = JSONObject()
            .put("saved_name", savedName)
            .put("folder", "Downloads")
            .put("size", size)
    }

    private fun saveToDownloads(
        ctx: Context,
        tmp: File,
        filename: String,
        contentType: String
    ): String {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, contentType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw CommandException("Downloads me file nahi bani.")
        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                tmp.inputStream().use { input -> input.copyTo(out, 256 * 1024) }
            } ?: throw CommandException("Downloads file khuli nahi.")
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (ignored: Exception) { }
            throw e
        }
        // Ek hi naam ki file pehle se ho to MediaStore naam badal deta hai;
        // asal naam wapas padh kar batao.
        var savedName = filename
        resolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                savedName = cursor.getString(0) ?: filename
            }
        }
        return savedName
    }

    // --------------------------------------------------------------- upload

    fun startUpload(ctx: Context, args: JSONObject): JSONObject {
        val key = args.optString("key").trim()
        val urlTemplate = args.optString("url_template").trim()
        val completeUrl = args.optString("complete_url").trim()
        if (key.isEmpty() || !urlTemplate.contains("{index}") || completeUrl.isEmpty()) {
            throw CommandException(
                "file_upload ke liye key, url_template aur complete_url chahiye."
            )
        }
        // Source abhi parkho taaki galti turant saamne aaye, job me nahi.
        val meta = sourceMeta(ctx, args)
        val job = newJob(
            "upload", meta.optString("filename"), meta.optLong("size")
        )
        val appCtx = ctx.applicationContext
        val argsCopy = JSONObject(args.toString())
        jobExecutor.execute {
            try {
                uploadToR2(appCtx, job, argsCopy, meta, key, urlTemplate, completeUrl)
                job.state = "done"
            } catch (e: Exception) {
                job.state = "error"
                job.error = e.message ?: e.javaClass.simpleName
            }
        }
        return JSONObject()
            .put("job_id", job.id)
            .put("state", "running")
            .put("filename", meta.optString("filename"))
            .put("size", meta.optLong("size"))
            .put("note", "Pragati file_status se dekho.")
    }

    private fun uploadToR2(
        ctx: Context,
        job: Job,
        args: JSONObject,
        meta: JSONObject,
        key: String,
        urlTemplate: String,
        completeUrl: String
    ) {
        val size = meta.optLong("size")
        val chunkSize = args.optInt("chunk_size", CHUNK_SIZE)
        val chunks = maxOf(1, ((size + chunkSize - 1) / chunkSize).toInt())
        val chunkSha = arrayOfNulls<String>(chunks)
        val source = openSource(ctx, args, meta)
        try {
            val futures = (0 until chunks).map { index ->
                chunkExecutor.submit<Unit> {
                    val length = chunkLength(size, chunks, index, chunkSize)
                    val bytes = source.readChunk(index.toLong() * chunkSize, length)
                    if (bytes.size != length) {
                        throw CommandException(
                            "tukda $index: $length byte chahiye, ${bytes.size} mile"
                        )
                    }
                    chunkSha[index] = sha256Hex(bytes)
                    val url = urlTemplate.replace("{index}", index.toString())
                    withRetries("tukda $index chadhana") { httpPutBytes(url, bytes) }
                    job.bytesDone.addAndGet(length.toLong())
                }
            }
            for (future in futures) {
                try {
                    future.get()
                } catch (e: Exception) {
                    throw CommandException(
                        e.cause?.message ?: e.message ?: "chadhai fail ho gayi"
                    )
                }
            }
        } finally {
            source.closer()
        }

        // Manifest relay par pakka karo (signed token complete_url me hai).
        val shaArray = JSONArray()
        for (sha in chunkSha) shaArray.put(sha ?: JSONObject.NULL)
        val payload = JSONObject()
            .put("key", key)
            .put("filename", meta.optString("filename"))
            .put("size", size)
            .put("content_type", meta.optString("content_type"))
            .put("chunks", chunks)
            .put("chunk_size", chunkSize)
            .put("chunk_sha256", shaArray)
        val body = payload.toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(completeUrl).post(body).build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string() ?: ""
            if (!response.isSuccessful) {
                throw CommandException(
                    "manifest pakka nahi hua (HTTP ${response.code}): $text"
                )
            }
        }
        job.result = JSONObject()
            .put("key", key)
            .put("filename", meta.optString("filename"))
            .put("size", size)
            .put("chunks", chunks)
    }
}
