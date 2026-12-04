package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.PrivateAssetFiles
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*

class PrivateAssetFilesTest {
    @Test fun `availability belongs to the storage directory of each instance`() {
        val base=Files.createTempDirectory("resume-storage-")
        val owner=Files.createDirectory(base.resolve("owner"))
        val other=Files.createDirectory(base.resolve("other"))
        val key=UUID.randomUUID().toString()
        val file=Files.write(owner.resolve(key),byteArrayOf(1))
        val link=other.resolve(key)
        try {
            assertTrue(PrivateAssetFiles.available(owner,key))
            assertFalse(PrivateAssetFiles.available(other,key))
            Files.createSymbolicLink(link,file)
            assertFalse(PrivateAssetFiles.available(other,key))
            for(invalid in listOf(null,"../$key",file.toString(),"missing"))assertFalse(PrivateAssetFiles.available(owner,invalid))
        } finally {
            Files.deleteIfExists(link);Files.deleteIfExists(file)
            Files.deleteIfExists(owner);Files.deleteIfExists(other);Files.deleteIfExists(base)
        }
    }
}
