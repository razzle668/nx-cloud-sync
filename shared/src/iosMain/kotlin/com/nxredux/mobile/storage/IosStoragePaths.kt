package com.nxredux.mobile.storage

import com.nxredux.mobile.library.Entry
import com.nxredux.mobile.library.RomsSource
import com.nxredux.mobile.runner.ContentRef
import com.nxredux.mobile.settings.FolderPicker
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.dataWithBytes
import platform.Foundation.dataWithContentsOfFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.writeToFile
import platform.posix.memcpy
import kotlinx.cinterop.BooleanVar

/**
 * Resolves iOS sandbox storage directories and provides atomic POSIX/Foundation file helpers:
 * - `Documents/NXRedux` for user-visible ROMs, Saves, States, and BIOS
 * - `Application Support/nx-cloud-sync` for SQLDelight DB, library index, and cloud-sync ledger
 * - `Caches/nx-cloud-sync` for artwork and temporary download chunks
 */
@OptIn(ExperimentalForeignApi::class)
object IosStoragePaths {
    private val fm: NSFileManager get() = NSFileManager.defaultManager

    val documentsDir: String by lazy {
        val paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
        (paths.firstOrNull() as? String) ?: "/tmp"
    }

    val homeDir: String by lazy {
        "$documentsDir/NXRedux".also { ensureDir(it) }
    }

    val appSupportDir: String by lazy {
        val paths = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        val base = (paths.firstOrNull() as? String) ?: "$documentsDir/Support"
        "$base/nx-cloud-sync".also { ensureDir(it) }
    }

    val cacheDir: String by lazy {
        val paths = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
        val base = (paths.firstOrNull() as? String) ?: "/tmp"
        "$base/nx-cloud-sync".also { ensureDir(it) }
    }

    val cloudSyncDir: String by lazy {
        "$appSupportDir/cloudsync".also { ensureDir(it) }
    }

    fun homeRef(): ContentRef = ContentRef(homeDir)

    fun ensureDir(path: String): Boolean {
        if (isDirectory(path)) return true
        return fm.createDirectoryAtPath(path, withIntermediateDirectories = true, attributes = null, error = null)
    }

    fun ensureParentDir(filePath: String) {
        val idx = filePath.lastIndexOf('/')
        if (idx > 0) ensureDir(filePath.substring(0, idx))
    }

    fun fileExists(path: String): Boolean = memScoped {
        val isDir = alloc<BooleanVar>()
        fm.fileExistsAtPath(path, isDirectory = isDir.ptr) && !isDir.value
    }

    fun isDirectory(path: String): Boolean = memScoped {
        val isDir = alloc<BooleanVar>()
        fm.fileExistsAtPath(path, isDirectory = isDir.ptr) && isDir.value
    }

    fun fileSize(path: String): Long {
        val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return 0L
        return (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
    }

    fun fileMtimeMs(path: String): Long {
        val attrs = fm.attributesOfItemAtPath(path, error = null) ?: return 0L
        val date = attrs[NSFileModificationDate] as? NSDate ?: return 0L
        return (date.timeIntervalSince1970 * 1000.0).toLong()
    }

    fun setFileMtimeMs(path: String, mtimeMs: Long) {
        if (mtimeMs <= 0L) return
        val date = NSDate(timeIntervalSinceReferenceDate = (mtimeMs.toDouble() / 1000.0) - 978307200.0)
        fm.setAttributes(mapOf(NSFileModificationDate to date), ofItemAtPath = path, error = null)
    }

    fun readText(path: String): String? {
        if (!fileExists(path)) return null
        return NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
    }

    fun readBytes(path: String): ByteArray? {
        if (!fileExists(path)) return null
        val data = NSData.dataWithContentsOfFile(path) ?: return null
        return data.toByteArray()
    }

    fun writeTextAtomically(path: String, text: String): Boolean =
        writeBytesAtomically(path, text.encodeToByteArray())

    fun writeBytesAtomically(path: String, bytes: ByteArray): Boolean {
        ensureParentDir(path)
        val data = bytes.toNSData()
        return data.writeToFile(path, atomically = true)
    }

    fun deleteFile(path: String): Boolean =
        fm.removeItemAtPath(path, error = null)

    fun moveFile(from: String, to: String): Boolean {
        ensureParentDir(to)
        if (fm.fileExistsAtPath(to)) {
            fm.removeItemAtPath(to, error = null)
        }
        return fm.moveItemAtPath(from, toPath = to, error = null)
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = ByteArray(CC_SHA256_DIGEST_LENGTH)
        bytes.usePinned { src ->
            digest.usePinned { dst ->
                CC_SHA256(src.addressOf(0), bytes.size.toUInt(), dst.addressOf(0).reinterpret())
            }
        }
        return digest.joinToString("") { b ->
            val v = b.toInt() and 0xFF
            v.toString(16).padStart(2, '0')
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
fun NSData.toByteArray(): ByteArray {
    val size = length.toInt()
    if (size <= 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytes, length)
    }
    return out
}

@OptIn(ExperimentalForeignApi::class)
fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.toULong())
    }
}

@OptIn(ExperimentalForeignApi::class)
class IosRomsSource : RomsSource {
    private val fm: NSFileManager get() = NSFileManager.defaultManager

    override suspend fun listChildren(dir: ContentRef): List<Entry> = withContext(Dispatchers.IO) {
        val path = dir.value
        if (!IosStoragePaths.isDirectory(path)) return@withContext emptyList()
        val names = fm.contentsOfDirectoryAtPath(path, error = null) ?: return@withContext emptyList()
        names.mapNotNull { item ->
            val name = item as? String ?: return@mapNotNull null
            if (name.startsWith(".")) return@mapNotNull null
            val childPath = "$path/$name"
            val isDir = IosStoragePaths.isDirectory(childPath)
            Entry(
                ref = ContentRef(childPath),
                name = name,
                isDirectory = isDir,
                sizeBytes = if (isDir) null else IosStoragePaths.fileSize(childPath),
                lastModified = IosStoragePaths.fileMtimeMs(childPath),
            )
        }
    }

    override suspend fun readText(file: ContentRef): String? = withContext(Dispatchers.IO) {
        IosStoragePaths.readText(file.value)
    }

    override suspend fun child(dir: ContentRef, name: String): Entry? = withContext(Dispatchers.IO) {
        val childPath = "${dir.value}/$name"
        if (!fm.fileExistsAtPath(childPath)) return@withContext null
        val isDir = IosStoragePaths.isDirectory(childPath)
        Entry(
            ref = ContentRef(childPath),
            name = name,
            isDirectory = isDir,
            sizeBytes = if (isDir) null else IosStoragePaths.fileSize(childPath),
            lastModified = IosStoragePaths.fileMtimeMs(childPath),
        )
    }

    override suspend fun readHead(file: ContentRef, max: Int): ByteArray? =
        readRange(file, 0L, max)

    override suspend fun readRange(file: ContentRef, offset: Long, length: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (!IosStoragePaths.fileExists(file.value) || length <= 0) return@withContext null
        val handle = NSFileHandle.fileHandleForReadingAtPath(file.value) ?: return@withContext null
        try {
            handle.seekToOffset(offset.toULong(), error = null)
            val data = handle.readDataUpToLength(length.toULong(), error = null) ?: return@withContext null
            data.toByteArray()
        } finally {
            handle.closeAndReturnError(null)
        }
    }

    override suspend fun canWrite(tree: ContentRef): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.ensureDir(tree.value) && fm.isWritableFileAtPath(tree.value)
    }

    override suspend fun createDirectory(parent: ContentRef, name: String): Entry? = withContext(Dispatchers.IO) {
        val childPath = "${parent.value}/$name"
        if (!IosStoragePaths.ensureDir(childPath)) return@withContext null
        Entry(
            ref = ContentRef(childPath),
            name = name,
            isDirectory = true,
            sizeBytes = null,
            lastModified = IosStoragePaths.fileMtimeMs(childPath),
        )
    }

    override suspend fun writeText(dir: ContentRef, name: String, text: String): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.writeTextAtomically("${dir.value}/$name", text)
    }

    override suspend fun writeBytes(dir: ContentRef, name: String, bytes: ByteArray): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.writeBytesAtomically("${dir.value}/$name", bytes)
    }

    override suspend fun delete(dir: ContentRef, name: String): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.deleteFile("${dir.value}/$name")
    }

    override suspend fun deleteEmptyDirectory(parent: ContentRef, name: String): Boolean = withContext(Dispatchers.IO) {
        val target = "${parent.value}/$name"
        if (!IosStoragePaths.isDirectory(target)) return@withContext false
        val contents = fm.contentsOfDirectoryAtPath(target, error = null)
        if (!contents.isNullOrEmpty()) return@withContext false
        IosStoragePaths.deleteFile(target)
    }

    override suspend fun rename(dir: ContentRef, from: String, to: String): Boolean = withContext(Dispatchers.IO) {
        val src = "${dir.value}/$from"
        val dst = "${dir.value}/$to"
        if (!fm.fileExistsAtPath(src) || fm.fileExistsAtPath(dst)) return@withContext false
        fm.moveItemAtPath(src, toPath = dst, error = null)
    }
}

class IosPrivateFiles : PrivateFiles {
    private val dir = "${IosStoragePaths.appSupportDir}/private".also { IosStoragePaths.ensureDir(it) }

    override suspend fun read(name: String): String? = withContext(Dispatchers.IO) {
        IosStoragePaths.readText("$dir/$name")
    }

    override suspend fun write(name: String, text: String) {
        withContext(Dispatchers.IO) {
            check(IosStoragePaths.writeTextAtomically("$dir/$name", text)) { "Could not write private file $name" }
        }
    }
}

class IosLibraryIndexStore : LibraryIndexStore {
    private val path = "${IosStoragePaths.appSupportDir}/library-index.json"

    override suspend fun read(): String? = withContext(Dispatchers.IO) {
        IosStoragePaths.readText(path)
    }

    override suspend fun write(text: String): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.writeTextAtomically(path, text)
    }

    override suspend fun delete() {
        withContext(Dispatchers.IO) {
            IosStoragePaths.deleteFile(path)
        }
    }
}

class IosSidecarStore : SidecarStore {
    private val root = "${IosStoragePaths.appSupportDir}/sidecars".also { IosStoragePaths.ensureDir(it) }

    private fun pathFor(sourceId: String, relativeDir: String, file: String): String {
        val safeSource = sourceId.replace('/', '_')
        val safeDir = relativeDir.trim('/').replace('/', '_').ifEmpty { "_root" }
        return "$root/$safeSource/$safeDir/$file"
    }

    override suspend fun read(sourceId: String, relativeDir: String, file: String): String? = withContext(Dispatchers.IO) {
        IosStoragePaths.readText(pathFor(sourceId, relativeDir, file))
    }

    override suspend fun write(sourceId: String, relativeDir: String, file: String, text: String): Boolean =
        withContext(Dispatchers.IO) {
            IosStoragePaths.writeTextAtomically(pathFor(sourceId, relativeDir, file), text)
        }

    @OptIn(ExperimentalForeignApi::class)
    override suspend fun list(sourceId: String, relativeDir: String): List<String> = withContext(Dispatchers.IO) {
        val safeSource = sourceId.replace('/', '_')
        val safeDir = relativeDir.trim('/').replace('/', '_').ifEmpty { "_root" }
        val dir = "$root/$safeSource/$safeDir"
        if (!IosStoragePaths.isDirectory(dir)) return@withContext emptyList()
        val items = NSFileManager.defaultManager.contentsOfDirectoryAtPath(dir, error = null) ?: return@withContext emptyList()
        items.mapNotNull { it as? String }
    }

    override suspend fun delete(sourceId: String, relativeDir: String, file: String): Boolean = withContext(Dispatchers.IO) {
        IosStoragePaths.deleteFile(pathFor(sourceId, relativeDir, file))
    }
}

class IosHomeLocator : HomeLocator {
    override val media: ContentRef = IosStoragePaths.homeRef()
    override fun current(): ContentRef = media
}

class IosFolderPicker : FolderPicker {
    override fun pickHome() {}
    override fun pickExtra() {}
    override fun forget(ref: ContentRef) {}
}
