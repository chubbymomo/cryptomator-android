package org.cryptomator.data.documents

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.cryptomator.cryptolib.api.Cryptor
import org.cryptomator.cryptolib.api.FileHeader
import org.cryptomator.data.cloud.crypto.CryptoFile
import org.cryptomator.data.cloud.crypto.Cryptors
import org.cryptomator.data.cloud.webdav.WebDavFile
import org.cryptomator.data.cloud.webdav.network.WebDavCompatibleHttpClient
import org.cryptomator.data.db.entities.DocumentMetadataEntity
import org.cryptomator.data.repository.DispatchingCloudContentRepository
import org.cryptomator.domain.CloudType
import org.cryptomator.domain.VaultPath
import org.cryptomator.domain.WebDavCloud
import org.cryptomator.util.named
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import timber.log.Timber

private val LOG = Timber.named("PersonalStreams")

/**
 * Personal build: reads vault files without downloading them first.
 *
 * Cryptomator encrypts a file as a header followed by independent chunks (32 KiB of cleartext each), so any part of a
 * file can be decrypted from its own chunks. [open] gives a [VaultStream] that fetches only the chunks it is asked
 * for, with HTTP range requests and some read-ahead, decrypts them in memory and hands them out. The encrypted chunks
 * it fetched are kept in an [EncryptedBlockCache], so a file that was read before can be read again, also offline,
 * while nothing decrypted is ever written to storage. Reading still needs the unlocked vault's key.
 *
 * Only WebDAV vaults (e.g. Nextcloud) and files without a pending upload are streamed; everything else returns null
 * from [open] and takes upstream's path of a full download into a local copy.
 */
@Singleton
class VaultStreams @Inject constructor(
	private val context: Context,
	private val metadataCache: DocumentMetadataCache,
	private val contentCache: DocumentContentCache,
	private val contentRepository: DispatchingCloudContentRepository,
	private val cryptors: Cryptors
) {

	val blockCache by lazy { EncryptedBlockCache(File(context.noBackupFilesDir, "personal-stream-cache"), MAX_CACHE_BYTES) }

	/**
	 * Whether [path] should be streamed rather than downloaded when another app opens it: media, or large files.
	 */
	fun shouldStream(path: VaultPath): Boolean {
		val metadata = metadataCache.cachedDocument(path) ?: return false
		val mime = metadata.mimeType ?: return false
		return mime.startsWith("video/") || mime.startsWith("audio/") || (metadata.size ?: 0L) >= LARGE_FILE_BYTES
	}

	/**
	 * A stream of [path]'s cleartext, or null if it can't be streamed and the caller should fall back to a download:
	 * not a WebDAV vault, vault locked, a local copy is current (e.g. a pending upload), or the size is unknown.
	 *
	 * Unless [verified] is false, the file is first checked in the cloud to be the listed version. Thumbnails skip that
	 * round trip: a file changed since its listing gets a new thumbnail once a listing shows the change.
	 */
	fun open(path: VaultPath, verified: Boolean = true): VaultStream? {
		try {
			if (path.vault.cloudType != CloudType.WEBDAV) {
				return null
			}
			val metadata = metadataCache.cachedDocument(path) ?: return null
			if (metadata.isFolder || metadata.isUploading) {
				return null
			}
			val size = metadata.size ?: return null
			val lastModified = metadata.lastModified ?: return null
			contentCache.currentCopy(path, metadata)?.let { copy ->
				contentCache.release(copy)
				return null // upstream reads its current local copy
			}
			val cryptor = cryptors.unlockedVault(path.vault)?.let { cryptors[it].get() } ?: return null
			val key = "${metadata.vaultId}_${metadata.id}_${lastModified / 1000}_$size"
			return VaultStream(cryptor, size, blockCache, key) { remoteFor(path, metadata, verified) }
		} catch (e: Exception) {
			LOG.w(e, "Can't stream ${metadataCache.logId(path)}, falling back to a download")
			return null
		}
	}

	/**
	 * Where [path]'s encrypted file is, looked up only once a chunk has to be fetched, so cached files open offline.
	 */
	private fun remoteFor(path: VaultPath, metadata: DocumentMetadataEntity, verified: Boolean): RangeSource {
		val cloudPath = metadataCache.readFromCloud(path)()
		val requested = contentRepository.file(metadataCache.parentFolder(cloudPath), cloudPath.name)
		val file = (if (verified) contentRepository.metadata(requested) else requested) as? CryptoFile ?: throw IOException("${metadataCache.logId(path)} is gone from the cloud")
		val encrypted = file.cloudFile as? WebDavFile ?: throw IOException("not a WebDAV file")
		val cloud = encrypted.cloud as? WebDavCloud ?: throw IOException("no WebDAV cloud")
		if (verified && file.modified?.time?.div(1000) != metadata.lastModified?.div(1000)) {
			throw IOException("${metadataCache.logId(path)} changed in the cloud; refresh the folder")
		}
		val url = (cloud.url().toHttpUrlOrNull() ?: throw IOException("bad cloud url")).newBuilder() //
			.addPathSegments(encrypted.path.removePrefix("/")) //
			.build() //
			.toString()
		return Remote(WebDavCompatibleHttpClient(cloud, context), url)
	}

	internal class Remote(private val client: WebDavCompatibleHttpClient, private val url: String) : RangeSource {

		/**
		 * Bytes [from] until [until] (exclusive) of the encrypted file.
		 */
		override fun read(from: Long, until: Long): ByteArray {
			val request = Request.Builder().get().url(url).header("Range", "bytes=$from-${until - 1}")
			client.execute(request).use { response ->
				val body = response.body ?: throw IOException("empty response")
				return when (response.code) {
					206 -> body.bytes()
					200 -> body.byteStream().use { input -> // server ignored the range
						var skip = from
						while (skip > 0) {
							val skipped = input.skip(skip)
							if (skipped <= 0) throw IOException("short response")
							skip -= skipped
						}
						val bytes = ByteArray((until - from).toInt())
						var read = 0
						while (read < bytes.size) {
							val n = input.read(bytes, read, bytes.size - read)
							if (n < 0) break
							read += n
						}
						bytes.copyOf(read)
					}
					else -> throw IOException("HTTP ${response.code}")
				}
			}
		}
	}

	companion object {

		const val MAX_CACHE_BYTES = 3L * 1024 * 1024 * 1024
		const val LARGE_FILE_BYTES = 16L * 1024 * 1024
	}
}

/**
 * Seekable cleartext of one vault file, see [VaultStreams]. Thread-safe; [close] it when done.
 */
class VaultStream(
	private val cryptor: Cryptor,
	val size: Long,
	private val cache: EncryptedBlockCache,
	private val key: String,
	remote: () -> RangeSource
) : AutoCloseable {

	private val remote by lazy(remote)
	private val headerSize = cryptor.fileHeaderCryptor().headerSize()
	private val cleartextChunk = cryptor.fileContentCryptor().cleartextChunkSize()
	private val ciphertextChunk = cryptor.fileContentCryptor().ciphertextChunkSize()
	private val chunks = ((size + cleartextChunk - 1) / cleartextChunk).toInt()
	private val ciphertextSize = headerSize + cryptor.fileContentCryptor().ciphertextSize(size)
	private val entry = cache.open(key, chunks + 1)
	private var header: FileHeader? = null
	private val decrypted = object : LinkedHashMap<Int, ByteArray>(16, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>?) = this.size > DECRYPTED_CHUNKS_KEPT
	}

	/**
	 * Copies up to [length] bytes from [position] into [into] and returns how many, 0 at the end.
	 */
	@Synchronized
	fun read(position: Long, length: Int, into: ByteArray, offset: Int = 0): Int {
		if (position >= size || length <= 0) {
			return 0
		}
		var copied = 0
		var at = position
		while (copied < length && at < size) {
			val index = (at / cleartextChunk).toInt()
			val chunk = chunk(index)
			val within = (at - index.toLong() * cleartextChunk).toInt()
			val n = minOf(length - copied, chunk.size - within)
			if (n <= 0) break
			System.arraycopy(chunk, within, into, offset + copied, n)
			copied += n
			at += n
		}
		return copied
	}

	private fun chunk(index: Int): ByteArray {
		decrypted[index]?.let { return it }
		val fileHeader = header ?: cryptor.fileHeaderCryptor().decryptHeader(ByteBuffer.wrap(segment(0))).also { header = it }
		val cleartext = cryptor.fileContentCryptor().decryptChunk(ByteBuffer.wrap(segment(index + 1)), index.toLong(), fileHeader, true)
		val bytes = ByteArray(cleartext.remaining()).also { cleartext.get(it) }
		decrypted[index] = bytes
		return bytes
	}

	/**
	 * The encrypted bytes of segment [segment]: 0 is the header, n + 1 is chunk n. Fetched with read-ahead if missing.
	 */
	private fun segment(segment: Int): ByteArray {
		if (!entry.has(segment)) {
			fetchFrom(segment)
		}
		return entry.read(start(segment), (end(segment) - start(segment)).toInt())
	}

	private fun fetchFrom(first: Int) {
		var last = first
		while (last + 1 <= chunks && last - first + 1 < READ_AHEAD_SEGMENTS && !entry.has(last + 1)) {
			last++
		}
		val bytes = remote.read(start(first), end(last))
		if (bytes.size.toLong() != end(last) - start(first)) {
			throw IOException("expected ${end(last) - start(first)} bytes, got ${bytes.size}")
		}
		entry.write(start(first), bytes, first..last)
	}

	private fun start(segment: Int): Long = if (segment == 0) 0L else headerSize + (segment - 1).toLong() * ciphertextChunk

	private fun end(segment: Int): Long = if (segment == 0) headerSize.toLong() else minOf(headerSize + segment.toLong() * ciphertextChunk, ciphertextSize)

	override fun close() {
		entry.close()
	}

	/**
	 * A read-only, seekable file descriptor of this stream for another app, e.g. a video player. Each read reports
	 * [onUse] (at most once a second), so the vault stays unlocked while it is read. Closes the stream when released.
	 */
	fun toFileDescriptor(context: Context, onUse: () -> Unit): ParcelFileDescriptor {
		val thread = HandlerThread("VaultStream").apply { start() }
		var lastUse = 0L
		val callback = object : ProxyFileDescriptorCallback() {
			override fun onGetSize(): Long = size

			override fun onRead(offset: Long, length: Int, data: ByteArray): Int {
				val now = System.currentTimeMillis()
				if (now - lastUse > 1000) {
					lastUse = now
					onUse()
				}
				try {
					return read(offset, length, data)
				} catch (e: Exception) {
					LOG.w(e, "Streamed read failed")
					throw ErrnoException("onRead", OsConstants.EIO)
				}
			}

			override fun onRelease() {
				close()
				thread.quitSafely()
			}
		}
		return context.getSystemService(StorageManager::class.java).openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
	}

	companion object {

		private const val READ_AHEAD_SEGMENTS = 64 // ~2 MiB per request
		private const val DECRYPTED_CHUNKS_KEPT = 32 // ~1 MiB of cleartext in memory
	}
}

/**
 * Encrypted chunks of vault files as fetched from the cloud, one sparse file per file version at the chunks' own
 * offsets, plus a map of which segments are present. Holds only ciphertext, so it's no less safe than the vault itself.
 * Least recently used entries are deleted once the chunks held exceed [maxBytes].
 */
class EncryptedBlockCache(private val directory: File, private val maxBytes: Long) {

	private val open: MutableSet<String> = Collections.synchronizedSet(HashSet())

	fun open(key: String, segments: Int): Entry {
		directory.mkdirs()
		open.add(key)
		return Entry(key, segments)
	}

	inner class Entry internal constructor(private val key: String, segments: Int) : AutoCloseable {

		private val data = File(directory, "$key.blk")
		private val mapFile = File(directory, "$key.map")
		private val present: BitSet = (if (mapFile.exists() && data.exists()) BitSet.valueOf(mapFile.readBytes()) else BitSet()).apply { clear(segments, maxOf(segments, length())) }
		private val file = RandomAccessFile(data, "rw")

		init {
			mapFile.setLastModified(System.currentTimeMillis())
		}

		fun has(segment: Int): Boolean = present[segment]

		fun read(position: Long, length: Int): ByteArray {
			val bytes = ByteArray(length)
			file.seek(position)
			file.readFully(bytes)
			return bytes
		}

		fun write(position: Long, bytes: ByteArray, segments: IntRange) {
			file.seek(position)
			file.write(bytes)
			present.set(segments.first, segments.last + 1)
			val tmp = File(directory, "$key.map.tmp")
			tmp.writeBytes(present.toByteArray())
			tmp.renameTo(mapFile)
			evictBeyondLimit()
		}

		override fun close() {
			file.close()
			open.remove(key)
		}
	}

	/**
	 * Bytes held, counting fetched data only (the files are sparse).
	 */
	fun size(): Long = entries().sumOf { heldBytes(it) }

	fun clear() {
		entries().filter { it.nameWithoutExtension !in open }.forEach(::deleteEntry)
	}

	private fun evictBeyondLimit() {
		val all = entries().sortedBy { it.lastModified() }
		var total = all.sumOf { heldBytes(it) }
		for (map in all) {
			if (total <= maxBytes) break
			if (map.nameWithoutExtension in open) continue
			total -= heldBytes(map)
			deleteEntry(map)
		}
	}

	private fun entries(): List<File> = directory.listFiles { f -> f.name.endsWith(".map") }?.toList() ?: emptyList()

	private fun heldBytes(map: File): Long = BitSet.valueOf(map.readBytes()).cardinality().toLong() * CHUNK_ESTIMATE

	private fun deleteEntry(map: File) {
		File(directory, "${map.nameWithoutExtension}.blk").delete()
		map.delete()
	}

	companion object {

		private const val CHUNK_ESTIMATE = 32 * 1024 + 48L
	}
}

/**
 * The encrypted file's bytes [from] until [until] (exclusive), e.g. by an HTTP range request.
 */
fun interface RangeSource {

	fun read(from: Long, until: Long): ByteArray
}
