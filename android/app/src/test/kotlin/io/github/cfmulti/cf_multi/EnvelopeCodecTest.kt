package io.github.cfmulti.cf_multi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class EnvelopeCodecTest {

    @Test
    fun frameRoundTrip() {
        val iv = ByteArray(12) { it.toByte() }
        val ciphertext = ByteArray(48) { (it * 7).toByte() }
        val frame = EnvelopeCodec.encode(iv, ciphertext)
        assertEquals(1, frame[0].toInt())
        assertEquals(12, frame[1].toInt())
        val decoded = EnvelopeCodec.decode(frame)
        assertArrayEquals(iv, decoded.iv)
        assertArrayEquals(ciphertext, decoded.ciphertext)
    }

    @Test
    fun rejectsBadVersion() {
        val frame = EnvelopeCodec.encode(ByteArray(12), ByteArray(16))
        frame[0] = 2
        assertIllegalArgument { EnvelopeCodec.decode(frame) }
    }

    @Test
    fun rejectsTruncatedFrames() {
        assertIllegalArgument { EnvelopeCodec.decode(ByteArray(0)) }
        assertIllegalArgument { EnvelopeCodec.decode(byteArrayOf(1, 12)) }
        val frame = EnvelopeCodec.encode(ByteArray(12), ByteArray(16))
        assertIllegalArgument { EnvelopeCodec.decode(frame.copyOf(frame.size - 1)) }
        // IV length claiming more than the frame holds.
        val lying = frame.copyOf()
        lying[1] = 16
        assertIllegalArgument { EnvelopeCodec.decode(lying.copyOf(20)) }
        // IV length below the GCM nonce size.
        val shortIv = frame.copyOf()
        shortIv[1] = 8
        assertIllegalArgument { EnvelopeCodec.decode(shortIv) }
    }

    @Test
    fun encodeRejectsBadInputs() {
        assertIllegalArgument { EnvelopeCodec.encode(ByteArray(8), ByteArray(16)) }
        assertIllegalArgument { EnvelopeCodec.encode(ByteArray(12), ByteArray(15)) }
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }
}

class Base64CodecTest {

    @Test
    fun knownVectors() {
        assertEquals("", Base64Codec.encode(ByteArray(0)))
        assertEquals("Zg==", Base64Codec.encode("f".toByteArray()))
        assertEquals("Zm8=", Base64Codec.encode("fo".toByteArray()))
        assertEquals("Zm9v", Base64Codec.encode("foo".toByteArray()))
        assertEquals("aGVsbG8=", Base64Codec.encode("hello".toByteArray()))
        assertArrayEquals("hello".toByteArray(), Base64Codec.decode("aGVsbG8="))
        assertArrayEquals(ByteArray(0), Base64Codec.decode(""))
    }

    @Test
    fun roundTripAllByteValues() {
        val data = ByteArray(256) { it.toByte() }
        val encoded = Base64Codec.encode(data)
        assertEquals(-1, encoded.indexOf('\n')) // NO_WRAP equivalent
        assertArrayEquals(data, Base64Codec.decode(encoded))
        for (length in 0..64) {
            val slice = data.copyOf(length)
            assertArrayEquals(slice, Base64Codec.decode(Base64Codec.encode(slice)))
        }
    }

    @Test
    fun rejectsMalformedInput() {
        for (bad in listOf(
            "aGVsbG8", // missing padding
            "aGVsbG8=\n", // whitespace / wrapping
            "aGVs bG8=",
            "aGVsbG8*",
            "====",
            "Zg=", // wrong length
            "Zg==Zg==", // padding in the middle
            "Zh==", // non-canonical trailing bits ("f" is Zg==)
            "Zm9=", // non-canonical trailing bits ("fo" is Zm8=)
        )) {
            try {
                Base64Codec.decode(bad)
                fail("expected IllegalArgumentException for: $bad")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }
}
