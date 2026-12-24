package org.wulingcluster.theme

import java.io.DataOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FontAssetTest {
    @get:Rule val dir = TemporaryFolder()

    @Test
    fun rejectRenamedAndTruncatedFonts() {
        val fake = dir.newFile("bogus.ttf")
        fake.writeText("invalid".repeat(50))
        assertThrows(IllegalArgumentException::class.java) { FontAsset.extension(fake) }
        DataOutputStream(fake.outputStream()).use {
            it.writeInt(0x00010000)
            it.writeShort(5)
            it.write(ByteArray(40))
        }
        assertThrows(IllegalArgumentException::class.java) { FontAsset.extension(fake) }
        DataOutputStream(fake.outputStream()).use {
            it.writeBytes("OTTO")
            it.writeShort(1)
            it.write(ByteArray(6))
            it.writeBytes("head")
            it.writeInt(0)
            it.writeInt(28)
            it.writeInt(1000)
        }
        assertThrows(IllegalArgumentException::class.java) { FontAsset.extension(fake) }
    }
}
