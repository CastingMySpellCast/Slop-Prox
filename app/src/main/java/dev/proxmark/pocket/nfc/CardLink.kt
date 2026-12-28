package dev.proxmark.pocket.nfc

import android.nfc.tech.MifareClassic
import android.nfc.tech.TagTechnology
import java.io.IOException

/** The tag left the field, or the system dropped its handle. Every card call may throw it. */
class CardGone(cause: Throwable? = null) : IOException("The card moved off the phone's NFC antenna", cause)

/**
 * A MIFARE Classic card as the dump and write logic sees it, so that logic runs without a phone.
 * A card that refuses a read or write ends its session: call [reselect] before the next command.
 * A wrong key needs no [reselect].
 */
interface ClassicCard {
    val size: Int
    val sectorCount: Int
    fun blocksIn(sector: Int): Int
    fun firstBlock(sector: Int): Int
    /** False for a wrong key. */
    fun authenticate(sector: Int, key: ByteArray, keyB: Boolean): Boolean
    /** Null when the card refuses. */
    fun read(block: Int): ByteArray?
    /** False when the card refuses. */
    fun write(block: Int, data: ByteArray): Boolean
    fun reselect()
}

/** A tag driven by raw commands: Type 2 (Ultralight, NTAG) or ISO 15693. */
interface RawCard {
    /** The tag's answer, or null when it gave none. Many phones report a refusal as a lost tag. */
    fun transceive(command: ByteArray): ByteArray?
    /** Selects the tag again, which throws [CardGone] when it is no longer there. */
    fun reselect()
}

internal class AndroidClassicCard(private val tech: MifareClassic, private val timeoutMs: Int = 800) : ClassicCard {
    fun open() {
        try {
            tech.connect()
            tech.timeout = timeoutMs
        } catch (e: Exception) {
            throw CardGone(e)
        }
    }

    override val size get() = tech.size
    override val sectorCount get() = tech.sectorCount
    override fun blocksIn(sector: Int) = tech.getBlockCountInSector(sector)
    override fun firstBlock(sector: Int) = tech.sectorToBlock(sector)

    override fun authenticate(sector: Int, key: ByteArray, keyB: Boolean): Boolean = guarded(false) {
        if (keyB) tech.authenticateSectorWithKeyB(sector, key) else tech.authenticateSectorWithKeyA(sector, key)
    }

    override fun read(block: Int): ByteArray? = guarded(null) { tech.readBlock(block) }

    override fun write(block: Int, data: ByteArray): Boolean = guarded(false) {
        tech.writeBlock(block, data)
        true
    }

    override fun reselect() {
        try {
            tech.close()
            tech.connect()
            tech.timeout = timeoutMs
        } catch (e: Exception) {
            throw CardGone(e)
        }
    }

    private inline fun <T> guarded(refused: T, call: () -> T): T {
        if (!tech.isConnected) throw CardGone()
        return try {
            call()
        } catch (e: android.nfc.TagLostException) {
            throw CardGone(e)
        } catch (e: SecurityException) {
            // "Tag is out of date": it left the field and was discovered again.
            throw CardGone(e)
        } catch (e: IOException) {
            refused
        }
    }
}

/** [send] is the technology's own transceive, which [TagTechnology] does not declare. */
internal class AndroidRawCard(
    private val tech: TagTechnology,
    private val send: (ByteArray) -> ByteArray,
    private val configure: () -> Unit = {}
) : RawCard {
    fun open() {
        try {
            tech.connect()
            configure()
        } catch (e: Exception) {
            throw CardGone(e)
        }
    }

    override fun transceive(command: ByteArray): ByteArray? {
        if (!tech.isConnected) throw CardGone()
        return try {
            send(command)
        } catch (e: SecurityException) {
            throw CardGone(e)
        } catch (e: IOException) {
            null
        }
    }

    override fun reselect() {
        try {
            tech.close()
            tech.connect()
            configure()
        } catch (e: Exception) {
            throw CardGone(e)
        }
    }
}
