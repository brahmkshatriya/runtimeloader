package dev.brahmkshatriya.runtimeloader.demo

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

var sharedCounter: Int by mutableIntStateOf(0)

// Non-state diagnostics owned by the host. Plugin code mutates these exact globals when its
// composable is entered, which lets every runtime prove shared host identity without causing an
// endless recomposition loop.
var pluginRenderCount: Int = 0
var diagnosticMode: Boolean = false

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class ExtensionEntry

interface Plugin {
    fun increment()

    @Composable
    fun BoxScope.Content()
}

@Composable
fun PluginHost(plugin: Plugin) {
    Box(modifier = Modifier.fillMaxSize()) {
        with(plugin) {
            Content()
        }
    }
}
