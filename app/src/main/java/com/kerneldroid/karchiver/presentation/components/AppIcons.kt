package com.kerneldroid.karchiver.presentation.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val mirror = isRtl && symbol.autoMirrored
    val fontFamily = if (filled) MaterialSymbolsRoundedFilled else MaterialSymbolsRoundedOutlined
    val textMeasurer = rememberTextMeasurer()
    val semMod = if (contentDescription != null) {
        Modifier.semantics {
            this.contentDescription = contentDescription
            this.role = Role.Image
        }
    } else {
        Modifier
    }
    Spacer(
        modifier = modifier
            .size(24.dp)
            .then(semMod)
            .drawWithCache {
                val maxPx = 256.dp.toPx()
                val rawPx = size.minDimension
                val targetPx = if (rawPx > 0f && rawPx < maxPx) rawPx else 24.dp.toPx()
                val fontSizeSp = (targetPx * 0.94f).toSp()
                val layoutResult = textMeasurer.measure(
                    text = symbol.ligature,
                    style = TextStyle(
                        color = tint,
                        fontFamily = fontFamily,
                        fontSize = fontSizeSp,
                        lineHeight = fontSizeSp,
                        letterSpacing = 0.sp,
                        fontFeatureSettings = "liga",
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                        lineHeightStyle = LineHeightStyle(
                            alignment = LineHeightStyle.Alignment.Center,
                            trim = LineHeightStyle.Trim.Both,
                        )
                    ),
                    softWrap = false,
                    maxLines = 1,
                )
                val topLeft = Offset(
                    x = (size.width - layoutResult.size.width) / 2f,
                    y = (size.height - layoutResult.size.height) / 2f,
                )
                onDrawBehind {
                    if (mirror) {
                        scale(scaleX = -1f, scaleY = 1f, pivot = center) {
                            drawText(textLayoutResult = layoutResult, color = tint, topLeft = topLeft)
                        }
                    } else {
                        drawText(textLayoutResult = layoutResult, color = tint, topLeft = topLeft)
                    }
                }
            }
    )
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
}
