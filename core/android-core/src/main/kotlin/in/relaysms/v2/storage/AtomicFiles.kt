package `in`.relaysms.v2.storage

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/**
 * Atomically writes [bytes] to [target] via temp file + fsync + ATOMIC_MOVE + parent directory fsync.
 */
internal fun writeFileAtomically(
    target: Path,
    tmpPrefix: String,
    bytes: ByteArray
) {
    val dir = target.parent ?: throw IllegalArgumentException("Target must have a parent directory: $target")
    Files.createDirectories(dir)
    val realDir = dir.toRealPath()
    val realTarget = realDir.resolve(target.fileName)
    val safePrefix = if (tmpPrefix.length >= 3) tmpPrefix else tmpPrefix.padEnd(3, '_')
    val tmp = Files.createTempFile(realDir, safePrefix, ".tmp")
    try {
        Files.write(tmp, bytes)
        FileChannel.open(tmp, WRITE).use { it.force(true) }
        Files.move(tmp, realTarget, ATOMIC_MOVE, REPLACE_EXISTING)
        FileChannel.open(realDir, READ).use { it.force(true) }
    } finally {
        Files.deleteIfExists(tmp)
    }
}
