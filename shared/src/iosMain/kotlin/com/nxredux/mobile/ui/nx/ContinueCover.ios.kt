package com.nxredux.mobile.ui.nx

import coil3.Bitmap
import coil3.size.Size
import coil3.transform.Transformation

private object IosLetterboxTrim : Transformation() {
    override val cacheKey: String = "nx.ios.letterboxTrim"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap = input
}

internal actual fun homeCoverTrim(): Transformation = IosLetterboxTrim
