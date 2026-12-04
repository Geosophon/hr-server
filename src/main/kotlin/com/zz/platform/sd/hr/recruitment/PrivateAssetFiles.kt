package com.zz.platform.sd.hr.recruitment

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Availability only; ownership and content checks still run before parsing. */
internal object PrivateAssetFiles {
    fun available(base:Path,key:Any?):Boolean {
        if(key !is String||!Regex("[a-f0-9-]{36}").matches(key))return false
        val location=base.resolve(key).normalize()
        return location.startsWith(base)&&Files.isRegularFile(location,NOFOLLOW_LINKS)&&Files.isReadable(location)
    }
}
