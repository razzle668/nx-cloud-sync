package com.nxredux.mobile.ui.nx

import coil3.Uri
import coil3.map.Mapper
import coil3.request.Options
import coil3.toUri
import com.nxredux.mobile.storage.FileRefs

private object IosFileRefArtMapper : Mapper<String, Uri> {
    override fun map(data: String, options: Options): Uri? {
        val path = FileRefs.artPath(data) ?: return null
        val encoded = path.replace("#", "%23").replace("?", "%3F")
        return "file://$encoded".toUri()
    }
}

internal actual fun fileRefMapper(): Mapper<String, *>? = IosFileRefArtMapper
