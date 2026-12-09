package dev.forgesworn.skative.data.export

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json

/** The three files one clip contributes to the zip (spec §28). A tutorial contributes one, `tutorials/<id>.mp4`. */
data class ExportMediaFiles(val clip: File, val thumb: File, val sticker: File)

/**
 * The zip file format itself, with no database or Android dependency so it
 * can be unit-tested with plain files in a temp dir: `manifest.json` first,
 * then `clips/<id>.mp4`, `thumbs/<id>.jpg` and `stickers/<id>.jpg` for every
 * clip the manifest lists, and `tutorials/<id>.mp4` for every tutorial video. [ScrapbookExporter] and [ScrapbookImporter] wrap
 * this with the database reads/writes and Android media paths.
 *
 * A zip on the way **in** is a file the rider chose with the document picker.
 * It need not be one Skative wrote, and every entry name in it is the author's
 * to choose -- so [mediaEntry] is the only way an entry becomes a destination,
 * and [read] refuses any destination that does not canonicalise to a file
 * directly inside the root it was given.
 */
object ScrapbookZip {

    const val MANIFEST_ENTRY = "manifest.json"

    /** The largest manifest read into memory. Far above any real scrapbook's rows, far below a phone's heap. */
    const val MAX_MANIFEST_BYTES: Long = 64L * 1024 * 1024

    /** The largest small top-level entry (`identity.json`) staged. */
    const val MAX_EXTRA_BYTES: Long = 64L * 1024

    /** The manifest of [zip]'s current entry, read with [MAX_MANIFEST_BYTES] as its ceiling. */
    fun readManifest(zip: java.io.InputStream): ScrapbookManifest {
        val text = readBounded(zip, MAX_MANIFEST_BYTES, MANIFEST_ENTRY).toString(Charsets.UTF_8)
        return json.decodeFromString(ScrapbookManifest.serializer(), text)
    }

    private fun readBounded(input: java.io.InputStream, limit: Long, name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        copyBounded(input, out, limit, name)
        return out.toByteArray()
    }

    private fun copyBounded(input: java.io.InputStream, output: OutputStream, limit: Long, name: String) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return
            total += read
            require(total <= limit) { "Not a Skative scrapbook export: $name is too large" }
            output.write(buffer, 0, read)
        }
    }

    /** Which of the media directories an entry belongs to. */
    enum class MediaKind(val prefix: String, val extension: String) {
        CLIP("clips/", ".mp4"),
        TAKE("takes/", ".mp4"),
        THUMB("thumbs/", ".jpg"),
        STICKER("stickers/", ".jpg"),

        /** A tutorial video (§29a): its name is the tutorial's id. */
        TUTORIAL("tutorials/", ".mp4"),
        PART("parts/", ".mp4"),
        PART_POSTER("partposters/", ".jpg"),
    }

    /**
     * A media entry that has been checked: its kind and the clip it belongs
     * to, or, for a [MediaKind.TUTORIAL], the tutorial ([clipId] is its id).
     */
    data class MediaEntry(val kind: MediaKind, val clipId: String)

    // encodeDefaults so schemaVersion (spec §28's "schema version") always
    // appears in the written JSON rather than being omitted because it
    // matches its default value.
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * The clip a media entry belongs to, or null if the name is not one this
     * format defines.
     *
     * The part after the prefix must be a plain file name: no separator of
     * either flavour, no dot segment, nothing empty. `clips/../../pwned.mp4` is
     * a valid zip entry name and an attempt to write outside the app's storage.
     */
    fun mediaEntry(entryName: String): MediaEntry? {
        val kind = MediaKind.entries.firstOrNull { entryName.startsWith(it.prefix) } ?: return null
        val rest = entryName.removePrefix(kind.prefix)
        if (rest.contains('/') || rest.contains('\\') || rest.contains("..")) return null
        if (!rest.endsWith(kind.extension)) return null
        val clipId = rest.removeSuffix(kind.extension)
        if (clipId.isEmpty() || clipId == "." || clipId.contains(File.separatorChar)) return null
        return MediaEntry(kind, clipId)
    }

    /** Returns the ids of the clips whose video file was not on this phone, so it is not in the zip. */
    fun write(
        outputStream: OutputStream,
        manifest: ScrapbookManifest,
        /** Small top-level entries written straight after the manifest, e.g. `identity.json`. */
        extras: Map<String, ByteArray> = emptyMap(),
        /** The video of each tutorial the manifest lists (§29a), or null for one with no file on this phone. */
        tutorialFileFor: (tutorialId: String) -> File? = { null },
        partFilesFor: (partId: String) -> Pair<File, File?>? = { null },
        takeFileFor: (sourceId: String) -> File? = { null },
        mediaFilesFor: (clipId: String) -> ExportMediaFiles,
    ): List<String> {
        val missingClips = mutableListOf<String>()
        ZipOutputStream(outputStream).use { zip ->
            // manifest.json must be written first: read() relies on that order
            // to stream clip files straight to disk without buffering the zip.
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(json.encodeToString(ScrapbookManifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
            zip.closeEntry()

            extras.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }

            for (source in manifest.sourceVideos) {
                takeFileFor(source.id)?.let { addFile(zip, "takes/${source.id}.mp4", it) }
            }
            for (clip in manifest.clips) {
                val files = mediaFilesFor(clip.id)
                if (!addFile(zip, "${MediaKind.CLIP.prefix}${clip.id}${MediaKind.CLIP.extension}", files.clip)) missingClips += clip.id
                addFile(zip, "${MediaKind.THUMB.prefix}${clip.id}${MediaKind.THUMB.extension}", files.thumb)
                addFile(zip, "${MediaKind.STICKER.prefix}${clip.id}${MediaKind.STICKER.extension}", files.sticker)
            }

            for (tutorial in manifest.tutorialVideos) {
                val file = tutorialFileFor(tutorial.id) ?: continue
                addFile(zip, "${MediaKind.TUTORIAL.prefix}${tutorial.id}${MediaKind.TUTORIAL.extension}", file)
            }
            for (part in manifest.parts) {
                val files = partFilesFor(part.id) ?: continue
                addFile(zip, "${MediaKind.PART.prefix}${part.id}${MediaKind.PART.extension}", files.first)
                files.second?.let { addFile(zip, "${MediaKind.PART_POSTER.prefix}${part.id}${MediaKind.PART_POSTER.extension}", it) }
            }
        }
        return missingClips
    }

    /**
     * Reads a zip [write] produced. [onManifest] fires once, synchronously,
     * right after the manifest entry is parsed and before any media entry is
     * processed, so a caller can compute per-id decisions (e.g. "this clip
     * already exists, skip its file") that [destinationFor] then uses -- both
     * calls happen on the same thread during this one pass over the stream.
     * Returns the parsed manifest; throws if the zip has none, or if a media
     * entry comes before it (nothing could be placed, and the restore would
     * otherwise report success with every clip dropped).
     *
     * Only entries [mediaEntry] accepts, plus the exact names in
     * [allowedEntries], are offered to [destinationFor] at all,
     * so a name like `clips/../../pwned.mp4` never becomes a destination. When
     * [root] is given, the resolved destination must additionally canonicalise
     * to a file directly inside it -- belt and braces for a caller that built
     * the path by concatenation.
     */
    fun read(
        inputStream: InputStream,
        root: File? = null,
        /** Exact top-level names to accept alongside the media entries. */
        allowedEntries: Set<String> = emptySet(),
        onManifest: (ScrapbookManifest) -> Unit = {},
        destinationFor: (entryName: String) -> File?,
    ): ScrapbookManifest {
        var manifest: ScrapbookManifest? = null
        ZipInputStream(inputStream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    if (entry.name == MANIFEST_ENTRY) {
                        require(manifest == null) { "Not a Skative scrapbook export: two manifest.json entries" }
                        val parsed = readManifest(zip)
                        // A zip from a *newer* build is the one case where
                        // reading on is worse than stopping: unknown fields are
                        // dropped silently, so the restore would appear to work
                        // and quietly discard whatever that version added --
                        // and the rider would have no way to tell. Reading an
                        // older zip is always fine, which is the other half of
                        // the version rule.
                        require(parsed.schemaVersion <= MANIFEST_SCHEMA_VERSION) {
                            "This backup was written by a newer version of Skative " +
                                "(format ${parsed.schemaVersion}; this build reads up to " +
                                "$MANIFEST_SCHEMA_VERSION). Update Skative and try again."
                        }
                        manifest = parsed
                        onManifest(parsed)
                    } else if (mediaEntry(entry.name) != null || entry.name in allowedEntries) {
                        val media = mediaEntry(entry.name) != null
                        require(!media || manifest != null) {
                            "Not a Skative scrapbook export: manifest.json must come before the media"
                        }
                        val destination = destinationFor(entry.name)?.takeIf { isContained(it, root) }
                        if (destination != null) {
                            destination.parentFile?.mkdirs()
                            // Media is bounded by the disk; a small entry by its own ceiling.
                            destination.outputStream().use { out ->
                                if (media) zip.copyTo(out) else copyBounded(zip, out, MAX_EXTRA_BYTES, entry.name)
                            }
                        }
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return manifest ?: throw IllegalArgumentException("Not a Skative scrapbook export: missing manifest.json")
    }

    /** Whether [destination] really lives directly inside [root]. */
    private fun isContained(destination: File, root: File?): Boolean = try {
        if (root == null) {
            true
        } else {
            // canonicalFile resolves `..` and symlinks; comparing the canonical
            // child against the canonical root is what makes the check mean
            // anything for a path that was built by concatenation.
            val rootPath = root.canonicalFile.path + File.separator
            val childPath = destination.canonicalFile.path
            childPath.startsWith(rootPath) &&
                !childPath.removePrefix(rootPath).contains(File.separatorChar)
        }
    } catch (_: Exception) {
        false
    }

    private fun addFile(zip: ZipOutputStream, entryName: String, file: File): Boolean {
        if (!file.exists()) return false
        zip.putNextEntry(ZipEntry(entryName))
        file.inputStream().use { it.copyTo(zip) }
        zip.closeEntry()
        return true
    }
}
