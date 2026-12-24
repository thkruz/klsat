package space.klsat.core.link

import java.util.Properties

/**
 * The values in a stored link file, a Java properties file. A file that is there is never taken for a new one, because
 * starting again would repeat numbers: an empty one, one with NUL bytes (left by a power failure) and one without the
 * state of link security are damaged. Throws [IllegalArgumentException] with a reason that holds no value.
 */
fun readLinkFile(bytes: ByteArray, scid: Int): Properties {
    val values = readProperties(bytes)
    require(!values.getProperty(linkPrefix(scid) + LINK_STATE).isNullOrEmpty()) { "the link state is missing" }
    return values
}

/** Properties from a whole file that a program wrote. It is never empty and holds no NUL byte. */
fun readProperties(bytes: ByteArray): Properties {
    require(bytes.isNotEmpty()) { "it is empty" }
    require(bytes.none { it == 0.toByte() }) { "it holds NUL bytes" }
    return Properties().also { it.load(bytes.inputStream()) }
}

/** What the names of all values for one spacecraft ID begin with. */
fun linkPrefix(scid: Int) = "link.%03x.".format(scid)

internal const val LINK_STATE = "sdls.state"
