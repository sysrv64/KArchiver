package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.kerneldroid.karchiver.R

@Immutable
data class AppSymbol(
    val ligature: String,
    val autoMirrored: Boolean = false,
)

private val MaterialSymbolsRoundedOutlined = FontFamily(
    Font(resId = R.font.material_symbols_rounded_outlined, weight = FontWeight.Normal)
)

private val MaterialSymbolsRoundedFilled = FontFamily(
    Font(resId = R.font.material_symbols_rounded_filled, weight = FontWeight.Normal)
)

@Composable
fun SymbolIcon(
    symbol: AppSymbol,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    filled: Boolean = false,
) {
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val semMod = if (contentDescription != null) {
        Modifier.semantics {
            this.contentDescription = contentDescription
            this.role = Role.Image
        }
    } else {
        Modifier
    }
    val mirrorMod = if (isRtl && symbol.autoMirrored) {
        Modifier.graphicsLayer { scaleX = -1f }
    } else {
        Modifier
    }
    BoxWithConstraints(
        modifier = modifier
            .size(24.dp)
            .then(semMod)
            .then(mirrorMod),
        contentAlignment = Alignment.Center,
    ) {
        val targetDp = if (maxWidth.isSpecified && maxWidth > 0.dp && maxWidth < 256.dp) maxWidth else 24.dp
        val fontSizeSp = with(density) { (targetDp * 0.94f).toSp() }
        Text(
            text = symbol.ligature,
            color = tint,
            fontFamily = if (filled) MaterialSymbolsRoundedFilled else MaterialSymbolsRoundedOutlined,
            fontSize = fontSizeSp,
            lineHeight = fontSizeSp,
            letterSpacing = 0.sp,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.wrapContentSize(align = Alignment.Center, unbounded = true),
            style = TextStyle(
                fontFeatureSettings = "liga",
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.Both,
                )
            )
        )
    }
}

@Composable
fun Icon(
    imageVector: AppSymbol,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    filled: Boolean = true,
) {
    SymbolIcon(
        symbol = imageVector,
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
        filled = filled,
    )
}

object AppSymbols {
    val Add = AppSymbol("add")
    val Android = AppSymbol("android")
    val Archive = AppSymbol("archive")
    val ArrowBack = AppSymbol("arrow_back", autoMirrored = true)
    val ArrowDownward = AppSymbol("arrow_downward")
    val ArrowUpward = AppSymbol("arrow_upward")
    val AudioFile = AppSymbol("audio_file")
    val BrightnessAuto = AppSymbol("brightness_auto")
    val CalendarMonth = AppSymbol("calendar_month")
    val Cancel = AppSymbol("cancel")
    val Check = AppSymbol("check")
    val CheckCircle = AppSymbol("check_circle")
    val ChevronRight = AppSymbol("chevron_right", autoMirrored = true)
    val Close = AppSymbol("close")
    val Code = AppSymbol("code")
    val Compress = AppSymbol("compress")
    val ContentCopy = AppSymbol("content_copy")
    val ContentCut = AppSymbol("content_cut")
    val ContentPaste = AppSymbol("content_paste")
    val Contrast = AppSymbol("contrast")
    val CreateNewFolder = AppSymbol("create_new_folder")
    val DarkMode = AppSymbol("dark_mode")
    val Delete = AppSymbol("delete")
    val DeleteSweep = AppSymbol("delete_sweep")
    val Description = AppSymbol("description")
    val Deselect = AppSymbol("deselect")
    val Download = AppSymbol("download")
    val Edit = AppSymbol("edit")
    val ErrorOutline = AppSymbol("error")
    val Folder = AppSymbol("folder")
    val FolderOpen = AppSymbol("folder_open")
    val FolderZip = AppSymbol("folder_zip")
    val GridView = AppSymbol("grid_view")
    val History = AppSymbol("history")
    val Home = AppSymbol("home")
    val Image = AppSymbol("image")
    val Info = AppSymbol("info")
    val InsertDriveFile = AppSymbol("draft")
    val KeyboardArrowUp = AppSymbol("keyboard_arrow_up")
    val LightMode = AppSymbol("light_mode")
    val Lock = AppSymbol("lock")
    val Memory = AppSymbol("memory")
    val Menu = AppSymbol("menu")
    val MoreVert = AppSymbol("more_vert")
    val NoteAdd = AppSymbol("note_add")
    val OpenInNew = AppSymbol("open_in_new", autoMirrored = true)
    val Palette = AppSymbol("palette")
    val Redo = AppSymbol("redo", autoMirrored = true)
    val Refresh = AppSymbol("refresh")
    val Restore = AppSymbol("restore")
    val Save = AppSymbol("save")
    val Schedule = AppSymbol("schedule")
    val SdStorage = AppSymbol("sd_storage")
    val Search = AppSymbol("search")
    val Security = AppSymbol("security")
    val SelectAll = AppSymbol("select_all")
    val Settings = AppSymbol("settings")
    val Share = AppSymbol("share")
    val Smartphone = AppSymbol("smartphone")
    val Sort = AppSymbol("sort", autoMirrored = true)
    val SortByAlpha = AppSymbol("sort_by_alpha")
    val Star = AppSymbol("star")
    val Storage = AppSymbol("storage")
    val Subtitles = AppSymbol("subtitles")
    val Translate = AppSymbol("translate")
    val Tune = AppSymbol("tune")
    val Undo = AppSymbol("undo", autoMirrored = true)
    val Usb = AppSymbol("usb")
    val Verified = AppSymbol("verified")
    val VideoFile = AppSymbol("video_file")
    val ViewAgenda = AppSymbol("view_agenda")
    val ViewList = AppSymbol("view_list", autoMirrored = true)
    val ViewModule = AppSymbol("view_module")
    val Visibility = AppSymbol("visibility")
    val VisibilityOff = AppSymbol("visibility_off")
    val Warning = AppSymbol("warning")
    val WarningAmber = AppSymbol("warning")
}
