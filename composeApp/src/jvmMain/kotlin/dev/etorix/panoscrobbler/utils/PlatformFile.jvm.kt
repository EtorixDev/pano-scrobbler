package dev.etorix.panoscrobbler.utils

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes

actual class PlatformFile actual constructor(private val fileUri: String) {

    private val file by lazy { File(URI(fileUri)) }

    actual val uri = fileUri

    private fun resolvedPath() = try {
        file.toPath().toRealPath()
    } catch (_: IOException) {
        file.toPath()
    }

    actual suspend fun isWritable() = withContext(Dispatchers.IO) {
        file.exists() && file.canWrite() && file.canRead()
    }

    actual fun name(): String = file.name

    actual fun length() = file.length()

    actual fun lastModified() = file.lastModified()

    actual suspend fun writeAppend(block: suspend (OutputStream) -> Unit) {
        withContext(Dispatchers.IO) {
            FileOutputStream(file, true).use {
                block(it)
            }
        }
    }

    actual suspend fun overwrite(block: suspend (OutputStream) -> Unit) {
        withContext(Dispatchers.IO) {
            FileOutputStream(file, false).use {
                block(it)
            }
        }
    }

    actual suspend fun replaceAtomically(writeTo: suspend (File) -> Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val targetPath = resolvedPath()
            val parentDir = targetPath.parent ?: return@withContext false
            val posixAttributes = try {
                Files.readAttributes(targetPath, PosixFileAttributes::class.java)
            } catch (_: Exception) {
                null
            }
            val staged = try {
                Files.createTempFile(parentDir, ".${targetPath.fileName}.", ".tmp").toFile()
            } catch (_: IOException) {
                return@withContext false
            }

            try {
                if (!writeTo(staged)) {
                    return@withContext false
                }

                if (posixAttributes != null) {
                    try {
                        val stagedView = Files.getFileAttributeView(
                            staged.toPath(),
                            PosixFileAttributeView::class.java,
                        ) ?: return@withContext false
                        if (stagedView.readAttributes().group() != posixAttributes.group()) {
                            stagedView.setGroup(posixAttributes.group())
                        }
                        stagedView.setPermissions(posixAttributes.permissions())
                    } catch (_: Exception) {
                        return@withContext false
                    }
                }

                FileChannel.open(staged.toPath(), StandardOpenOption.WRITE).use { channel ->
                    channel.force(true)
                }

                try {
                    Files.move(
                        staged.toPath(),
                        targetPath,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(
                        staged.toPath(),
                        targetPath,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                true
            } finally {
                if (staged.exists()) {
                    staged.delete()
                }
            }
        }

    actual suspend fun read(block: suspend (InputStream) -> Unit) {
        withContext(Dispatchers.IO) {
            FileInputStream(file).use {
                block(it)
            }
        }
    }

    actual suspend fun readLastNBytes(n: Long, block: suspend (InputStream, Boolean) -> Unit) {
        withContext(Dispatchers.IO) {
            FileInputStream(file).use { fis ->
                val length = file.length()
                val nExceedsLength = length > n

                if (nExceedsLength)
                    fis.channel.position(length - n)
                block(fis, nExceedsLength)
            }
        }
    }

    actual fun takePersistableUriPermission(readWrite: Boolean) {
    }

    actual fun releasePersistableUriPermission(readWrite: Boolean) {
    }

}
