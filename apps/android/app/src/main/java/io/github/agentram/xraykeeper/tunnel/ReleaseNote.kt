package io.github.agentram.xraykeeper.tunnel

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/** A quiet note at the end of Home: nothing moves when it appears, and nothing is installed by itself. */
@Composable
internal fun ReleaseNote(release: Release, close: () -> Unit) {
    val context = LocalContext.current
    val open = openPage()
    val updater = remember { context.packageManager.updater(context.packageName) }
    val file = remember(release) {
        release.file(context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode).takeIf { updater == null }
    }
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalTokens.current.line), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.release_title, release.version.toString()), style = MaterialTheme.typography.titleSmall)
            if (release.summary.isNotEmpty()) Text(release.summary, style = MaterialTheme.typography.bodyMedium)
            val how = if (updater != null) stringResource(R.string.release_updater, updater)
                else if (file != null) stringResource(R.string.release_how) else null
            how?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (file != null) OutlinedButton(onClick = { open(file) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.release_download))
                }
                TextButton(onClick = { open(release.page) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.release_page))
                }
                TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.close)) }
            }
        }
    }
}

/** Opens an address in the browser; a phone without one shows the address. */
@Composable
internal fun openPage(): (String) -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val browser = LocalUriHandler.current
    return { address ->
        runCatching { browser.openUri(address) }.onFailure {
            Toast.makeText(context, resources.getString(R.string.release_no_browser, address), Toast.LENGTH_LONG).show()
        }
    }
}
