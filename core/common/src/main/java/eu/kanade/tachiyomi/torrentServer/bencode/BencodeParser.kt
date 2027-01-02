package eu.kanade.tachiyomi.torrentServer.bencode

import java.io.EOFException
import java.io.InputStream
import java.util.TreeMap

class BencodeParser private constructor(private val input: InputStream) {
    private var totalElements = 0
    private var totalBytes = 0L
    companion object {
        fun parse(input: InputStream): BencodeValue {
            val parser = BencodeParser(input)
            val result = parser.parseValue(parser.readNextByte())
            require(input.read() == -1) { "Unexpected extra data" }
            return result
        }

        private const val BYTE_CHAR_LOWERCASE_I: Byte = 'i'.code.toByte()
        private const val BYTE_CHAR_LOWERCASE_L: Byte = 'l'.code.toByte()
        private const val BYTE_CHAR_LOWERCASE_D: Byte = 'd'.code.toByte()
        private const val BYTE_CHAR_LOWERCASE_E: Byte = 'e'.code.toByte()
        private const val BYTE_CHAR_COLON: Byte = ':'.code.toByte()
        private const val BYTE_CHAR_HYPHEN: Byte = '-'.code.toByte()
        private const val BYTE_CHAR_0: Byte = '0'.code.toByte()
        private const val BYTE_CHAR_1: Byte = '1'.code.toByte()
        private const val BYTE_CHAR_9: Byte = '9'.code.toByte()
        private const val MAX_BYTE_STRING_LENGTH = 32 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 64L * 1024 * 1024
        private const val MAX_TOTAL_ELEMENTS = 100_000
        private const val MAX_NESTING_DEPTH = 64
        private const val MAX_NUMBER_LENGTH = 20
    }

    private fun parseValue(head: Byte, depth: Int = 0): BencodeValue {
        require(depth <= MAX_NESTING_DEPTH) { "Bencode nesting depth exceeded" }
        totalElements++
        require(totalElements <= MAX_TOTAL_ELEMENTS) { "Bencode element limit exceeded" }
        return when (head) {
            BYTE_CHAR_LOWERCASE_I -> parseInteger()
            in BYTE_CHAR_0..BYTE_CHAR_9 -> parseByteString(head)
            BYTE_CHAR_LOWERCASE_L -> parseList(depth + 1)
            BYTE_CHAR_LOWERCASE_D -> parseDictionary(depth + 1)
            else -> throw IllegalArgumentException("Unexpected value type")
        }
    }

    private fun parseInteger(): BencodeValue.Integer {
        val result = parseNumberHelper(readNextByte(), BYTE_CHAR_LOWERCASE_E)
        return BencodeValue.Integer(result)
    }

    private fun parseByteString(head: Byte): BencodeValue.ByteString {
        val length = parseStringLength(head)
        totalBytes += length
        require(totalBytes <= MAX_TOTAL_BYTES) { "Bencode total payload size exceeded" }
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read == -1) throw EOFException()
            offset += read
        }
        return BencodeValue.ByteString(result)
    }

    private fun parseStringLength(head: Byte): Int {
        val result = parseNumberHelper(head, BYTE_CHAR_COLON)
        require(result in 0..MAX_BYTE_STRING_LENGTH) { "Invalid string length: $result" }
        return result.toInt()
    }

    private fun parseList(depth: Int): BencodeValue.List {
        val result = ArrayList<BencodeValue>()
        while (true) {
            val b = readNextByte()
            if (b == BYTE_CHAR_LOWERCASE_E) break
            result.add(parseValue(b, depth))
        }
        return BencodeValue.List(result)
    }

    private fun parseDictionary(depth: Int): BencodeValue.Dictionary {
        val result = TreeMap<BencodeValue.ByteString, BencodeValue>()
        while (true) {
            val b = readNextByte()
            if (b == BYTE_CHAR_LOWERCASE_E) break
            val key = parseByteString(b)
            require(result.isEmpty() || result.lastKey() < key) { "Dictionary keys out of order" }
            result[key] = parseValue(readNextByte(), depth)
        }
        return BencodeValue.Dictionary(result)
    }

    private fun parseNumberHelper(head: Byte, terminatingCharacter: Byte): Long {
        val sb = StringBuilder()
        var b = head
        do {
            val ok: Boolean = when {
                sb.isEmpty() -> b == BYTE_CHAR_HYPHEN || (b in BYTE_CHAR_0..BYTE_CHAR_9)
                sb.contentEquals("0") -> false
                sb.contentEquals("-") -> (b in BYTE_CHAR_1..BYTE_CHAR_9)
                else -> (b in BYTE_CHAR_0..BYTE_CHAR_9)
            }
            require(ok) { "Unexpected integer character" }
            require(sb.length < MAX_NUMBER_LENGTH) { "Bencode integer token too long" }
            sb.append(Char(b.toInt() and 0xFF))
        } while ((readNextByte().also { b = it }) != terminatingCharacter)
        return sb.toString().toLong()
    }

    private fun readNextByte(): Byte {
        val result = input.read()
        if (result == -1) throw EOFException()
        return result.toByte()
    }
}
