package com.music.connect.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle

/**
 * "Built with ♥ in New Hampshire, USA", as the family's apps say it (SuperAwesomeMagicalHealth's
 * About), the heart in the theme's colour and read out as "love".
 */
@Composable
fun BuiltWith(modifier: Modifier = Modifier, textAlign: TextAlign = TextAlign.Center) {
    val heart = MaterialTheme.colorScheme.primary
    Text(
        buildAnnotatedString {
            append("Built with ")
            // U+FE0E: the heart as text (in the theme's colour), not an emoji.
            withStyle(SpanStyle(color = heart)) { append("♥︎") }
            append(" in New Hampshire, USA")
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = textAlign,
        modifier = modifier.semantics { contentDescription = "Built with love in New Hampshire, USA" },
    )
}
