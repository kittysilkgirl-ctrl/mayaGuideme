package maya.data.notes

import java.io.InputStream
import java.io.OutputStream

/**
 * Pure-JVM streaming authenticated encryption seam (`AES256_GCM_HKDF_4KB`) for local media blobs so
 * binary image bytes stream straight from memory into `.enc` files without plaintext disk writes.
 */
interface MediaStreamingCipher {
    fun newEncryptingStream(destination: OutputStream, associatedData: ByteArray): OutputStream
    fun newDecryptingStream(source: InputStream, associatedData: ByteArray): InputStream
}
