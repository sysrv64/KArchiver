package com.kerneldroid.karchiver.presentation.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.kerneldroid.karchiver.R
import com.kerneldroid.karchiver.data.SortBy

@Composable
fun sortLabel(sort: SortBy): String = when (sort) {
    SortBy.NAME -> stringResource(R.string.word_name)
    SortBy.DATE -> stringResource(R.string.word_date)
    SortBy.SIZE -> stringResource(R.string.word_size)
    SortBy.TYPE -> stringResource(R.string.word_type)
}
