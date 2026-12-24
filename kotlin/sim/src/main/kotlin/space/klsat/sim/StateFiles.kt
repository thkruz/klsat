package space.klsat.sim

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties
import space.klsat.core.KeyValueStore
import space.klsat.core.link.linkPrefix
import space.klsat.core.link.readLinkFile
import space.klsat.core.link.readProperties

/** Another program has the file. */
class StateInUse(message: String) : Exception(message)

/** A state file that cannot be read. Nothing is replaced: its numbers may still be needed. */
class StateUnreadable(message: String) : Exception(message)

/** The file that all craft shared before. */
private const val OLD_FILE = "kv.properties"

/** A properties file that belongs to this process until [close]. [read] throws when the text is damaged. */
private class StateFile(private val file: File, private val what: String, read: (ByteArray) -> Properties) : Closeable {
    private val lockFile = RandomAccessFile(File(file.path + ".lock"), "rw")
    val isNew: Boolean
    val props: Properties

    init {
        val lock = try { lockFile.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
        if (lock == null) {
            lockFile.close()
            throw StateInUse("another simulator already runs $what in this folder (${file.path} is in use). Stop it, or start another craft. A copy of the same craft in another folder repeats its keys and numbers.")
        }
        isNew = !file.exists()
        props = if (isNew) Properties() else try { read(file.readBytes()) } catch (e: Exception) {
            close()
            val old = File(file.absoluteFile.parentFile, OLD_FILE)
            val both = if (old.exists()) " Move ${old.path} away too: it can hold older values of the same craft, and they would be used again." else ""
            throw StateUnreadable("the state file ${file.path} cannot be read (${e.message}). Move it away to start $what with a new state, then resynchronize link security.$both")
        }
    }

    fun write() {
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { props.store(it, null) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    /** On the disk before it replaces the old file, and at no time is there no file: link security counts on it. */
    fun writeForGood() {
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { props.store(it, null); it.fd.sync() }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // The new name is in the directory, which Windows cannot open for this.
        val folder = try { FileChannel.open(file.absoluteFile.parentFile.toPath(), StandardOpenOption.READ) } catch (_: IOException) { return }
        folder.use { it.force(true) }
    }

    override fun close() = lockFile.close()
}

/**
 * What one craft keeps in [folder]; every put is written through. The space link has its own file, named after the
 * spacecraft ID because keys and numbers belong to that. Only this one is synced, so the craft without the link pays
 * nothing for it. Both are locked: two simulators with the same keys and numbers would send the same IVs.
 */
class FileKeyValueStore(folder: File, craftId: String, scid: Int?) : KeyValueStore, Closeable {
    private val craft: StateFile
    private val link: StateFile?

    init {
        folder.mkdirs()
        // The file that all craft shared before. It is read for a new state only, and it stays for the other craft.
        val oldFile = File(folder, OLD_FILE)
        fun <T> readOld(read: (ByteArray) -> T): T = try { read(oldFile.readBytes()) } catch (e: Exception) {
            throw StateUnreadable("the old state file ${oldFile.path} cannot be read (${e.message}). Move it away to start without its values, then resynchronize link security.")
        }
        val old by lazy { if (oldFile.exists()) readOld(::readProperties) else Properties() }
        fun StateFile.take(names: (String) -> Boolean) { for (name in old.stringPropertyNames()) if (names(name)) props[name] = old.getProperty(name) }
        val name = craftId.map { if (it.isLetterOrDigit() && it.code < 128 || it == '-') "$it" else "_%04x".format(it.code) }.joinToString("")
        craft = StateFile(File(folder, "craft-$name.properties"), "craft $craftId") { bytes -> Properties().also { it.load(bytes.inputStream()) } }
        try {
            if (craft.isNew) craft.take { !it.startsWith(LINK) }
            link = scid?.let { id ->
                val hex = "%03x".format(id)
                StateFile(File(folder, "link-$hex.properties"), "spacecraft ID 0x$hex") { readLinkFile(it, id) }.also { f ->
                    try {
                        if (f.isNew) f.take { it.startsWith(linkPrefix(id)) }
                        if (!f.props.isEmpty && f.isNew) { readOld { readLinkFile(it, id) }; f.writeForGood() }
                    } catch (e: Exception) { f.close(); throw e }
                }
            }
            if (craft.isNew && !craft.props.isEmpty) craft.write()
        } catch (e: Exception) { craft.close(); throw e }
    }

    private fun fileOf(key: String) = if (link != null && key.startsWith(LINK)) link else craft

    @Synchronized override fun getString(key: String): String? = fileOf(key).props.getProperty(key)
    @Synchronized override fun putString(key: String, value: String) {
        val file = fileOf(key)
        val before = file.props.getProperty(key)
        file.props.setProperty(key, value)
        try {
            if (file === craft) file.write() else file.writeForGood()
        } catch (e: Exception) {
            // The caller goes on with the old value, so a later put of another key must not store this one.
            if (before == null) file.props.remove(key) else file.props.setProperty(key, before)
            throw e
        }
    }

    override fun close() { link?.close(); craft.close() }

    private companion object { const val LINK = "link." }
}
