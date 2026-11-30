package org.mihomet.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.mihomet.app.ui.design2.D2IconAction

/** Keep the title first; move actions below it only when the available width requires it. */
@Composable
fun D2BackHeader(
    title: String,
    backContentDescription: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {}
) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val titleWidth = (maxWidth - 72.dp).coerceAtLeast(0.dp)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(Modifier.padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                D2IconAction(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    backContentDescription,
                    onBack,
                    tint = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.widthIn(max = titleWidth).padding(vertical = 4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
        }
    }
}
