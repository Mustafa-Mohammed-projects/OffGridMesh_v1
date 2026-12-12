package com.offgrid.mesh.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** ألوان الحالات: أخضر زمردي = متصل، كهرماني = جسر/ترحيل، أحمر مرجاني = مؤقت/تنبيه. */
object Ogm {
    val Charcoal = Color(0xFF0D0F12)
    val Card = Color(0xFF171C24)
    val CardHi = Color(0xFF1F2632)
    val Emerald = Color(0xFF2ED8A3)
    val Amber = Color(0xFFFFB020)
    val Coral = Color(0xFFFF5C6C)
    val TextHi = Color(0xFFEAF0F7)
    val TextLo = Color(0xFF93A1B5)
}

private val scheme = darkColorScheme(
    primary = Ogm.Emerald, onPrimary = Color(0xFF00382A),
    secondary = Ogm.Amber, onSecondary = Color(0xFF3A2600),
    tertiary = Ogm.Coral, onTertiary = Color(0xFF3F0010),
    background = Ogm.Charcoal, onBackground = Ogm.TextHi,
    surface = Ogm.Card, onSurface = Ogm.TextHi,
    surfaceVariant = Ogm.CardHi, onSurfaceVariant = Ogm.TextLo,
    outline = Color(0xFF3A4556),
    error = Ogm.Coral,
)

private val shapes = Shapes(
    small = RoundedCornerShape(16.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(24.dp),
)

@Composable
fun OgmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
}
