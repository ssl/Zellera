package zel.net.crypto

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.spec.RSAPrivateCrtKeySpec
import java.security.spec.RSAPrivateKeySpec
import javax.crypto.Cipher

class RsaCrypto(
    modulusHex: String,
    privateExponentHex: String,
) {
    private val modulus = BigInteger(modulusHex, RADIX_HEX)
    private val key: PrivateKey =
        BigInteger(privateExponentHex, RADIX_HEX).let { exponent ->
            KeyFactory
                .getInstance("RSA")
                .generatePrivate(crtSpec(modulus, exponent) ?: RSAPrivateKeySpec(modulus, exponent))
        }
    private val blockBytes = (modulus.bitLength() + Byte.SIZE_BITS - 1) / Byte.SIZE_BITS

    /** The payload of a block `00 02 <at least 8 random bytes> 00 payload`. */
    fun decrypt(block: ByteArray): ByteArray {
        refuseUnless(block.size == blockBytes) { "block of ${block.size} bytes, key takes $blockBytes" }
        val opened = applyKey(block)
        refuseUnless(opened[0] == ZERO && opened[1] == TYPE_ENCRYPT) { "block not sealed for this key" }
        val separator =
            (HEADER_BYTES until opened.size).firstOrNull { opened[it] == ZERO }
                ?: throw GeneralSecurityException("block has no payload")
        refuseUnless(separator - HEADER_BYTES >= MIN_PAD_BYTES) { "block padding shorter than $MIN_PAD_BYTES bytes" }
        return opened.copyOfRange(separator + 1, opened.size)
    }

    /** The block `00 01 FF.. 00 payload` under the private exponent. */
    fun sign(payload: ByteArray): ByteArray {
        val padBytes = blockBytes - HEADER_BYTES - 1 - payload.size
        refuseUnless(padBytes >= MIN_PAD_BYTES) { "${payload.size} bytes do not fit a $blockBytes byte block" }
        val block = ByteArray(blockBytes)
        block[1] = TYPE_SIGN
        block.fill(PAD, HEADER_BYTES, HEADER_BYTES + padBytes)
        payload.copyInto(block, HEADER_BYTES + padBytes + 1)
        return applyKey(block)
    }

    /** `block ^ d mod n`; a block not below the modulus is refused. */
    private fun applyKey(block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key)
        val digits = cipher.doFinal(block)
        return ByteArray(blockBytes - digits.size) + digits
    }

    private companion object {
        val PUBLIC_EXPONENT: BigInteger = BigInteger.valueOf(0x10001)
        const val FACTOR_TRIES = 64L
        const val RADIX_HEX = 16
        const val HEADER_BYTES = 2
        const val MIN_PAD_BYTES = 8
        const val ZERO: Byte = 0
        const val TYPE_SIGN: Byte = 1
        const val TYPE_ENCRYPT: Byte = 2
        const val PAD: Byte = -1

        fun crtSpec(
            n: BigInteger,
            d: BigInteger,
        ): RSAPrivateCrtKeySpec? {
            val p = factorOf(n, d) ?: return null
            val q = n / p
            val one = BigInteger.ONE
            return RSAPrivateCrtKeySpec(
                n,
                PUBLIC_EXPONENT,
                d,
                p,
                q,
                d.mod(p - one),
                d.mod(q - one),
                q.modInverse(p),
            )
        }

        fun factorOf(
            n: BigInteger,
            d: BigInteger,
        ): BigInteger? {
            val k = PUBLIC_EXPONENT * d - BigInteger.ONE
            if (k.signum() <= 0 || k.testBit(0)) return null
            val odd = k.shiftRight(k.lowestSetBit)
            val minusOne = n - BigInteger.ONE
            for (base in 2L..FACTOR_TRIES) {
                var x = BigInteger.valueOf(base).modPow(odd, n)
                repeat(k.lowestSetBit) {
                    val next = x.modPow(BigInteger.TWO, n)
                    if (next == BigInteger.ONE && x != BigInteger.ONE && x != minusOne) {
                        return (x - BigInteger.ONE).gcd(n).takeIf { factor -> factor > BigInteger.ONE && factor < n }
                    }
                    x = next
                }
            }
            return null
        }

        private inline fun refuseUnless(
            holds: Boolean,
            problem: () -> String,
        ) {
            if (!holds) throw GeneralSecurityException(problem())
        }
    }
}
