// SPDX-License-Identifier: GPL-3.0-only
package com.kerneldroid.karchiver.data.elevation

import java.io.File

internal data class OrdinarySpaceRow(
    val directory: File?,
    val actor: String?,
    val availableBytes: Long?,
    val requiredBytes: Long?,
    val identity: Any?
)

internal data class OrdinarySpaceQuote(val destination: OrdinarySpaceRow, val staging: OrdinarySpaceRow?,
    val sharedUpperBound: Boolean = false)
