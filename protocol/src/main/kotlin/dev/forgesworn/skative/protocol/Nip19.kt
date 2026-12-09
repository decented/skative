package dev.forgesworn.skative.protocol

/**
 * NIP-19 bech32-encoded entities: the three plain 32-byte forms Skative needs
 * -- `npub` (a public key), `nsec` (a secret key) and `note` (an event id) --
 * and `nevent`, which carries an event id plus hints about where to find it.
 *
 * `nevent` exists here for one job: "open this in another Nostr client"
 * (decisions v0.2 §14). A bare `note1` names the event and nothing else, so a
 * client that has never spoken to the relay it is on cannot fetch it; the
 * relay and author hints are what make the hand-off actually land.
 *
 * `naddr` is here for the same job done properly on a *replaceable* event.
 * Skative's claims (30580) and spots (30581) are addressable: editing one
 * publishes a new event under the same coordinate, so an `nevent` handed to
 * another client names a version that the next edit throws away, while an
 * `naddr` goes on naming whatever the claim says now. `nprofile` and `nrelay`
 * are still not implemented -- nothing produces or consumes them yet.
 */
object Nip19 {

    private const val HRP_NPUB = "npub"
    private const val HRP_NSEC = "nsec"
    private const val HRP_NOTE = "note"
    private const val HRP_NEVENT = "nevent"
    private const val HRP_NADDR = "naddr"

    private const val TLV_SPECIAL = 0
    private const val TLV_RELAY = 1
    private const val TLV_AUTHOR = 2
    private const val TLV_KIND = 3

    /** How many relay hints an `nevent` carries. Enough to find it, short enough to paste. */
    const val MAX_RELAY_HINTS: Int = 3

    fun encodeNpub(publicKeyHex: String): String = encode(HRP_NPUB, publicKeyHex)

    fun encodeNsec(secretKeyHex: String): String = encode(HRP_NSEC, secretKeyHex)

    fun encodeNote(eventIdHex: String): String = encode(HRP_NOTE, eventIdHex)

    fun decodeNpub(npub: String): String = decode(npub, HRP_NPUB)

    fun decodeNsec(nsec: String): String = decode(nsec, HRP_NSEC)

    fun decodeNote(note: String): String = decode(note, HRP_NOTE)

    /**
     * An `nevent`: the event id, plus the hints a stranger's client needs to
     * find it.
     *
     * NIP-19's TLV, in the NIP's own order: `0` the id (always, exactly 32
     * bytes), `1` a relay url per entry as ASCII, `2` the author, `3` the kind
     * as a four-byte big-endian integer. Relay hints are capped at
     * [MAX_RELAY_HINTS], because the point of a hint is to be short enough to
     * fit in a URI somebody can paste, and a client that cannot reach the
     * first three will not be saved by the fourth.
     */
    fun encodeNevent(
        eventIdHex: String,
        relays: List<String> = emptyList(),
        authorPubkeyHex: String? = null,
        kind: Int? = null,
    ): String {
        val id = eventIdHex.hexToBytes()
        require(id.size == 32) { "nevent encodes exactly a 32-byte id, got ${id.size}" }
        val tlv = ArrayList<Byte>()
        fun entry(type: Int, value: ByteArray) {
            // A TLV entry's length is one byte, so anything longer than 255
            // cannot be represented and is dropped rather than truncated: half
            // a relay url is a worse hint than none.
            if (value.size > 255) return
            tlv.add(type.toByte())
            tlv.add(value.size.toByte())
            value.forEach { tlv.add(it) }
        }
        entry(TLV_SPECIAL, id)
        // UTF-8, like every other string in a TLV. US-ASCII turned any
        // non-ASCII character in a relay url into a `?` without saying so, so
        // an internationalised host came out as a hint that points nowhere.
        // NIP-19 does not forbid it and the length rule above still applies.
        relays.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_RELAY_HINTS)
            .forEach { entry(TLV_RELAY, it.toByteArray(Charsets.UTF_8)) }
        authorPubkeyHex?.takeIf { it.isNotBlank() }?.let { author ->
            val bytes = runCatching { author.hexToBytes() }.getOrNull()
            if (bytes != null && bytes.size == 32) entry(TLV_AUTHOR, bytes)
        }
        kind?.let { value -> entry(TLV_KIND, kindBytes(value)) }
        return Bech32.encode(HRP_NEVENT, tlv.toByteArray())
    }

    /** The event id out of an `nevent`, ignoring every hint. Throws on anything else. */
    fun decodeNeventId(nevent: String): String {
        val bytes = Bech32.decode(nevent, HRP_NEVENT).getOrThrow()
        var index = 0
        while (index + 2 <= bytes.size) {
            val type = bytes[index].toInt() and 0xff
            val length = bytes[index + 1].toInt() and 0xff
            val start = index + 2
            require(start + length <= bytes.size) { "nevent TLV runs off the end" }
            if (type == TLV_SPECIAL) {
                require(length == 32) { "an nevent's id is 32 bytes, got $length" }
                return bytes.copyOfRange(start, start + length).toHex()
            }
            index = start + length
        }
        throw IllegalArgumentException("that nevent carries no event id")
    }

    /**
     * An `naddr`: the coordinate of a replaceable event -- its kind, its
     * author and its `d` tag -- plus relay hints.
     *
     * Same TLV as `nevent`, with one difference that matters: `0` is the `d`
     * tag as UTF-8 and not a 32-byte id, so it is variable-length and may be
     * empty (a kind with no `d` tag is still addressable). Author and kind are
     * mandatory here rather than optional; without them the entry names
     * nothing.
     */
    fun encodeNaddr(
        kind: Int,
        authorPubkeyHex: String,
        dTag: String,
        relays: List<String> = emptyList(),
    ): String {
        val author = authorPubkeyHex.hexToBytes()
        require(author.size == 32) { "an naddr's author is 32 bytes, got ${author.size}" }
        val identifier = dTag.toByteArray(Charsets.UTF_8)
        require(identifier.size <= 255) { "an naddr's d tag must fit in one TLV entry" }

        val tlv = mutableListOf<Byte>()
        fun entry(type: Int, value: ByteArray) {
            // A TLV entry's length is one byte; a hint too long to represent is
            // dropped rather than truncated, as in encodeNevent.
            if (value.size > 255) return
            tlv.add(type.toByte())
            tlv.add(value.size.toByte())
            value.forEach { tlv.add(it) }
        }

        entry(TLV_SPECIAL, identifier)
        relays.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_RELAY_HINTS)
            .forEach { entry(TLV_RELAY, it.toByteArray(Charsets.UTF_8)) }
        entry(TLV_AUTHOR, author)
        entry(TLV_KIND, kindBytes(kind))
        return Bech32.encode(HRP_NADDR, tlv.toByteArray())
    }

    /** The coordinate an `naddr` names, and the relays it suggests looking on. */
    data class Naddr(
        val kind: Int,
        val authorPubkeyHex: String,
        val dTag: String,
        val relays: List<String> = emptyList(),
    ) {
        /** The `<kind>:<pubkey>:<d>` form Nostr uses in an `a` tag. */
        val address: String get() = "$kind:$authorPubkeyHex:$dTag"
    }

    /** Reads an `naddr` back. Throws on anything that is not one. */
    fun decodeNaddr(naddr: String): Naddr {
        val bytes = Bech32.decode(naddr, HRP_NADDR).getOrThrow()
        var identifier: String? = null
        var author: String? = null
        var kind: Int? = null
        val relays = mutableListOf<String>()
        var index = 0
        while (index + 2 <= bytes.size) {
            val type = bytes[index].toInt() and 0xff
            val length = bytes[index + 1].toInt() and 0xff
            val start = index + 2
            require(start + length <= bytes.size) { "naddr TLV runs off the end" }
            val value = bytes.copyOfRange(start, start + length)
            when (type) {
                TLV_SPECIAL -> identifier = String(value, Charsets.UTF_8)
                TLV_RELAY -> relays += String(value, Charsets.UTF_8)
                TLV_AUTHOR -> {
                    require(length == 32) { "an naddr's author is 32 bytes, got $length" }
                    author = value.toHex()
                }

                TLV_KIND -> {
                    require(length == 4) { "an naddr's kind is 4 bytes, got $length" }
                    kind = ((value[0].toInt() and 0xff) shl 24) or
                        ((value[1].toInt() and 0xff) shl 16) or
                        ((value[2].toInt() and 0xff) shl 8) or
                        (value[3].toInt() and 0xff)
                }
                // An unknown TLV type is skipped, not fatal: NIP-19 may grow.
            }
            index = start + length
        }
        return Naddr(
            kind = requireNotNull(kind) { "that naddr carries no kind" },
            authorPubkeyHex = requireNotNull(author) { "that naddr carries no author" },
            dTag = requireNotNull(identifier) { "that naddr carries no identifier" },
            relays = relays,
        )
    }

    private fun kindBytes(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(),
        (value ushr 16).toByte(),
        (value ushr 8).toByte(),
        value.toByte(),
    )

    private fun encode(hrp: String, hex: String): String {
        val bytes = hex.hexToBytes()
        require(bytes.size == 32) { "$hrp encodes exactly 32 bytes, got ${bytes.size}" }
        return Bech32.encode(hrp, bytes)
    }

    private fun decode(value: String, expectedHrp: String): String {
        val bytes = Bech32.decode(value, expectedHrp).getOrThrow()
        require(bytes.size == 32) { "$expectedHrp must decode to exactly 32 bytes, got ${bytes.size}" }
        return bytes.toHex()
    }
}
