package com.foldlink.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun AppMonogramBadge(name: String, packageName: String, sizeDp: Int = 52) {
    val palette = listOf(
        Color(0xFF0284C7),
        Color(0xFF4F46E5),
        Color(0xFF059669),
        Color(0xFFD97706),
        Color(0xFFDB2777),
        Color(0xFF7C3AED),
        Color(0xFF0D9488),
        Color(0xFFEA580C)
    )
    val hash = (packageName.hashCode() and 0x7FFFFFFF) % palette.size
    val bg = palette[hash]
    val initials = name.trim()
        .split(" ", "-", "_")
        .filter { it.isNotEmpty() }
        .take(2)
        .joinToString("") { it.first().uppercaseChar().toString() }
        .ifBlank { "A" }

    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bg),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = initials,
            color = Color.White,
            fontSize = (sizeDp * 0.38f).sp,
            fontWeight = FontWeight.Bold
        )
    }
}
