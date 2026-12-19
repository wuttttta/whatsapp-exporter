package io.github.wuttttta.waexporter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import io.github.wuttttta.waexporter.ui.AppScreen

class MainActivity : ComponentActivity() {
    private val vm: ExportViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppTheme { AppScreen(vm) } }
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val green = Color(0xFF2E5E4E)
    val scheme = if (isSystemInDarkTheme()) {
        darkColorScheme(primary = Color(0xFF8FD3B6), secondary = Color(0xFF8FD3B6))
    } else {
        lightColorScheme(primary = green, secondary = green)
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
