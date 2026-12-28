package io.github.kid141252010.fantastic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kid141252010.fantastic.R
import io.github.kid141252010.fantastic.data.ContentRating

internal val ContentRating.iconRes: Int get() = when (this) {
    ContentRating.Explicit -> R.drawable.ic_rating_explicit
    ContentRating.Clean -> R.drawable.ic_rating_clean
}

internal val ContentRating.descriptionRes: Int get() = when (this) {
    ContentRating.Explicit -> R.string.rating_explicit
    ContentRating.Clean -> R.string.rating_clean
}

@Composable
internal fun RatedTitle(
    text: String,
    contentRating: ContentRating?,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = 1,
    textAlign: TextAlign? = null,
) {
    if (contentRating == null) {
        Text(text, modifier, style = style, color = color, maxLines = maxLines, textAlign = textAlign, overflow = TextOverflow.Ellipsis)
        return
    }
    // Reserve the badge before ellipsizing the title, but keep it next to short text.
    Row(modifier, verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (textAlign == TextAlign.Center) Arrangement.Center else Arrangement.Start) {
        Text(text, Modifier.weight(1f, fill = false), style = style, color = color,
            maxLines = maxLines, textAlign = textAlign, overflow = TextOverflow.Ellipsis)
        val foreground = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
        val size = with(LocalDensity.current) { (if (style.fontSize.isSp) style.fontSize * .75f else 12.sp).toDp() }
        Icon(painterResource(contentRating.iconRes), stringResource(contentRating.descriptionRes),
            Modifier.padding(start = 4.dp).size(size), tint = foreground.copy(alpha = foreground.alpha * .5f))
    }
}
