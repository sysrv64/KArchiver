package com.kerneldroid.karchiver.presentation.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import com.kerneldroid.karchiver.ui.theme.LocalMicroAnimationsEnabled
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import com.kerneldroid.karchiver.ui.theme.KArchiverMotion
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.SearchBar
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kerneldroid.karchiver.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClose: () -> Unit,
    placeholder: String? = null,
    onSearch: ((String) -> Unit)? = null,
    autoFocus: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null
) {
    val focusRequester = remember { FocusRequester() }
    val searchState = rememberSearchBarState()
    val input = rememberControlledInput(query, onQueryChange)
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val sidePadding by animateDpAsState(
        targetValue = if (focused) 12.dp else 24.dp,
        animationSpec = if (LocalMicroAnimationsEnabled.current) spring() else snap(),
        label = "searchFocusGrow"
    )
    LaunchedEffect(autoFocus) { if (autoFocus) focusRequester.requestFocus() }
    val resolvedPlaceholder = placeholder ?: stringResource(R.string.library_search_files)
    SearchBar(
        state = searchState,
        inputField = {
            SearchBarDefaults.InputField(
                textFieldState = input.field,
                searchBarState = searchState,
                onSearch = { q ->
                    input.flush(onQueryChange)
                    focusManager.clearFocus()
                    onSearch?.invoke(q)
                },
                modifier = Modifier
                    .focusRequester(focusRequester)
                    .onFocusChanged { focused = it.isFocused },
                placeholder = { Text(resolvedPlaceholder) },
                leadingIcon = {
                    IconButton(onClick = onClose) { Icon(AppSymbols.ArrowBack, stringResource(R.string.library_desc_back)) }
                },
                trailingIcon = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (trailingContent != null) trailingContent()
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { onQueryChange("") }) { Icon(AppSymbols.Close, stringResource(R.string.library_desc_clear)) }
                        }
                    }
                }
            )
        },
        modifier = Modifier
            .statusBarsPadding()
            .fillMaxWidth()
            .padding(horizontal = sidePadding, vertical = 4.dp)
    )
}

@Composable
internal fun SearchableTopBar(
    searchActive: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
    placeholder: String? = null,
    label: String = "searchableTopBar",
    onSearch: ((String) -> Unit)? = null,
    autoFocus: Boolean = true,
    searchTrailingContent: (@Composable () -> Unit)? = null,
    normalContent: @Composable () -> Unit
) {
    AnimatedContent(
        targetState = searchActive,
        transitionSpec = {
            val dir = if (targetState) -1 else 1
            (fadeIn(KArchiverMotion.fastFade) +
                slideInVertically(KArchiverMotion.snappySpatial) { dir * (it / 4) }) togetherWith
                (fadeOut(KArchiverMotion.fastFade) +
                    slideOutVertically(KArchiverMotion.snappySpatial) { -dir * (it / 4) }) using
                SizeTransform(clip = true) { _, _ -> KArchiverMotion.snappySize }
        },
        label = label
    ) { isSearching ->
        if (isSearching) {
            FileSearchField(
                query = query,
                onQueryChange = onQueryChange,
                onClose = onCloseSearch,
                placeholder = placeholder,
                onSearch = onSearch,
                autoFocus = autoFocus,
                trailingContent = searchTrailingContent
            )
        } else {
            normalContent()
        }
    }
}
