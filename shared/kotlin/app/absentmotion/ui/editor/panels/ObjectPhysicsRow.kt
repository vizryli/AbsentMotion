package app.absentmotion.ui.editor.panels

import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.absentmotion.R
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.bakeObjectPhysics
import app.absentmotion.editor.fitObjectHitbox
import app.absentmotion.model.Layer

@Composable
internal fun ObjectPhysicsRow(state: EditorState, layer: Layer, enabled: Boolean) {
    val context = LocalContext.current
    val picture = layer.mediaFill?.takeIf { !it.video }?.uri
    LaunchedEffect(layer.id, picture) { if (enabled && picture != null) state.fitObjectHitbox(context, layer.id) }
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
        app.absentmotion.ui.home.AccentPill(stringResource(R.string.object_physics_bake), Modifier.fillMaxWidth(), enabled) {
            state.playing = false
            val done = state.bakeObjectPhysics(layer.id)
            Toast.makeText(context, if (done) R.string.object_physics_baked else R.string.object_physics_bake_none, Toast.LENGTH_SHORT).show()
        }
    }
}
