package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val CinemaDarkColorScheme =
  darkColorScheme(
    primary = CineOrange,
    onPrimary = CineBackground,
    secondary = CineCyan,
    onSecondary = CineBackground,
    tertiary = CineRed,
    background = CineBackground,
    onBackground = CineTextPrimary,
    surface = CineSurface,
    onSurface = CineTextPrimary,
    surfaceVariant = CineSurfaceVariant,
    onSurfaceVariant = CineTextSecondary,
  )

@Composable
fun MyApplicationTheme(
  content: @Composable () -> Unit,
) {
  MaterialTheme(
    colorScheme = CinemaDarkColorScheme,
    typography = Typography,
    content = content,
  )
}
