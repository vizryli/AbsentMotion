package app.absentmotion.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.absentmotion.editor.EditorPanel
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.HitboxMode
import app.absentmotion.editor.ObjectHitbox
import app.absentmotion.editor.ObjectPhysicsStore
import app.absentmotion.editor.Place
import app.absentmotion.editor.objectHitbox
import app.absentmotion.editor.objectPhysicsEffect
import app.absentmotion.editor.objectPhysicsIndex
import app.absentmotion.editor.objectPhysicsPlace
import app.absentmotion.editor.place
import app.absentmotion.editor.unplaced
import app.absentmotion.model.Layer
import app.absentmotion.model.formatFloats
import app.absentmotion.model.withEffect
import app.absentmotion.model.withEffectProperty
import app.absentmotion.physics.PVertex
import app.absentmotion.ui.theme.Am
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private class HitboxView(val layer: Layer, val index: Int, val hitbox: ObjectHitbox, val place: Place)

private fun hitboxView(state: EditorState, last: Array<Place?>): HitboxView? {
    if (state.playing) return null
    val layer = state.selected ?: return null
    val ms = state.sampleMs
    if (!layer.activeAt(ms)) return null
    val effect = layer.objectPhysicsEffect() ?: return null
    val index = layer.objectPhysicsIndex()
    val scene = state.scene
    val world = ObjectPhysicsStore.peek(scene)
    val place = if (world == null) last[0] ?: scene.place(layer, ms)
    else world.worldPlace(layer.id, ms)?.also { last[0] = it } ?: scene.place(layer, ms).also { last[0] = null }
    val at = layer.at(ms, scene.fps)
    val hitbox = world?.hitbox(layer.id) ?: objectHitbox(at, effect, ms, scene.fps) ?: return null
    return HitboxView(layer, index, hitbox, place)
}

private fun Place.toScreen(p: PVertex, scale: Float, offset: Offset): Offset {
    val turn = Math.toRadians(rot.toDouble())
    val c = cos(turn).toFloat()
    val s = sin(turn).toFloat()
    val lx = (p.x.toFloat() - px) * sx
    val ly = (p.y.toFloat() - py) * sy
    return Offset((x + lx * c - ly * s) * scale, (y + lx * s + ly * c) * scale) + offset
}

private fun Place.toLocal(screen: Offset, scale: Float, offset: Offset): PVertex {
    val (lx, ly) = unplaced((screen.x - offset.x) / scale, (screen.y - offset.y) / scale)
    return PVertex(lx.toDouble(), ly.toDouble())
}

private fun EditorState.setHitbox(index: Int, values: Map<String, Pair<String, String>>) {
    editSelected("object-hitbox-$index-${values.keys.sorted().joinToString()}") { l ->
        l.withEffect(index) { e ->
            values.entries.fold(e) { node, (name, typed) -> node.withEffectProperty(name, typed.first, typed.second, l.t, l.snap) }
        }
    }
}

private fun number(value: Double) = formatFloats(floatArrayOf(value.toFloat()))

private fun pointsText(points: List<PVertex>) = formatFloats(points.flatMap { listOf(it.x.toFloat(), it.y.toFloat()) }.toFloatArray())

@Composable
internal fun HitboxOverlay(state: EditorState, scale: Float, offset: Offset) {
    val version by ObjectPhysicsStore.version.collectAsState()
    val ms = state.sampleMs
    val last = remember(state.selectedId) { arrayOfNulls<Place>(1) }
    val view = remember(state.scene, ms, state.selectedId, state.playing, version) { hitboxView(state, last) } ?: return
    val place = view.place
    val hitbox = view.hitbox
    val outlines = hitbox.outlines.map { poly -> poly.map { place.toScreen(it, scale, offset) } }
    val parts = hitbox.parts.map { poly -> poly.map { place.toScreen(it, scale, offset) } }
    Canvas(Modifier.fillMaxSize()) {
        for (poly in parts) {
            if (poly.size < 3) continue
            val path = Path()
            poly.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
            path.close()
            drawPath(path, Am.Gold.copy(alpha = 0.10f))
            drawPath(path, Am.Gold.copy(alpha = 0.35f), style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))))
        }
        for (poly in outlines) {
            if (poly.size < 2) continue
            val path = Path()
            poly.forEachIndexed { i, p -> if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
            path.close()
            drawPath(path, Color.Black.copy(alpha = 0.45f), style = Stroke(3.dp.toPx()))
            drawPath(path, Am.Gold, style = Stroke(1.5.dp.toPx()))
        }
    }
    if (state.panel != EditorPanel.Effects || view.index < 0) return
    val frame = hitbox.frame
    val index = view.index
    val latest by rememberUpdatedState(view)
    val zoom by rememberUpdatedState(scale)
    val shift by rememberUpdatedState(offset)
    fun local(finger: Offset) = latest.place.toLocal(finger, zoom, shift)
    if (hitbox.mode == HitboxMode.Polygon) {
        val points = hitbox.points
        points.forEachIndexed { i, unit ->
            key(view.layer.id, "p", i, points.size) {
                HitDot(state, place.toScreen(frame.fromUnit(unit.x, unit.y), scale, offset), 20.dp, 12.dp, Am.Gold,
                    onLongPress = {
                        val now = latest.hitbox.points
                        if (now.size > 3 && i < now.size) {
                            state.setHitbox(index, mapOf("points" to ("text" to pointsText(now.filterIndexed { j, _ -> j != i }))))
                            state.endGesture()
                        }
                    },
                ) { finger ->
                    val now = latest.hitbox.points
                    if (i < now.size) {
                        val q = local(finger)
                        val u = latest.hitbox.frame.toUnit(q.x, q.y)
                        state.setHitbox(index, mapOf("points" to ("text" to pointsText(now.mapIndexed { j, p -> if (j == i) u else p }))))
                    }
                }
            }
        }
        points.indices.forEach { i ->
            val a = points[i]
            val b = points[(i + 1) % points.size]
            val mid = PVertex((a.x + b.x) / 2, (a.y + b.y) / 2)
            key(view.layer.id, "m", i, points.size) {
                HitDot(state, place.toScreen(frame.fromUnit(mid.x, mid.y), scale, offset), 16.dp, 8.dp, Color.White, onTap = {
                    val now = latest.hitbox.points
                    if (i < now.size) {
                        val next = now.toMutableList().apply { add(i + 1, mid) }
                        state.setHitbox(index, mapOf("points" to ("text" to pointsText(next))))
                        state.endGesture()
                    }
                })
            }
        }
    } else {
        listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0).forEachIndexed { corner, (ux, uy) ->
            key(view.layer.id, "c", corner) {
                HitDot(state, place.toScreen(frame.fromUnit(ux, uy), scale, offset), 20.dp, 12.dp, Am.Gold) { finger ->
                    val f = latest.hitbox.frame
                    val q = local(finger)
                    val dx = q.x - f.cx - f.ox
                    val dy = q.y - f.cy - f.oy
                    val r = Math.toRadians(f.rot)
                    val x = dx * cos(r) + dy * sin(r)
                    val y = -dx * sin(r) + dy * cos(r)
                    state.setHitbox(index, mapOf(
                        "hitWidth" to ("float" to number((abs(x) / f.hw).coerceIn(0.01, 10.0))),
                        "hitHeight" to ("float" to number((abs(y) / f.hh).coerceIn(0.01, 10.0))),
                    ))
                }
            }
        }
    }
    key(view.layer.id, "center") {
        HitDot(state, place.toScreen(frame.center, scale, offset), 20.dp, 12.dp, Color.White) { finger ->
            val f = latest.hitbox.frame
            val q = local(finger)
            state.setHitbox(index, mapOf("hitOffsetX" to ("float" to number(q.x - f.cx)), "hitOffsetY" to ("float" to number(q.y - f.cy))))
        }
    }
    key(view.layer.id, "turn") {
        HitDot(state, place.toScreen(frame.fromUnit(0.0, -1.35), scale, offset), 20.dp, 10.dp, Am.Gold) { finger ->
            val f = latest.hitbox.frame
            val q = local(finger)
            val deg = Math.toDegrees(atan2(q.y - f.cy - f.oy, q.x - f.cx - f.ox)) + 90.0
            val wrapped = ((deg + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
            state.setHitbox(index, mapOf("hitRotation" to ("float" to number(wrapped.roundToInt().toDouble()))))
        }
    }
}

@Composable
private fun HitDot(state: EditorState, at: Offset, reach: Dp, dot: Dp, color: Color, onTap: (() -> Unit)? = null, onLongPress: (() -> Unit)? = null, onDrag: ((Offset) -> Unit)? = null) {
    val now by rememberUpdatedState(at)
    val drag by rememberUpdatedState(onDrag)
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onLongPress)
    var modifier = Modifier.placedAt { IntOffset((at.x - reach.toPx()).roundToInt(), (at.y - reach.toPx()).roundToInt()) }.size(reach * 2)
    if (onDrag != null) modifier = modifier.pointerInput(Unit) {
        var finger = Offset.Zero
        detectDragGestures(onDragStart = { finger = now }, onDragEnd = { state.endGesture() }, onDragCancel = { state.endGesture() }) { change, delta ->
            change.consume()
            finger += delta
            drag?.invoke(finger)
        }
    }
    if (onTap != null || onLongPress != null) modifier = modifier.pointerInput("tap") {
        detectTapGestures(onTap = { tap?.invoke() }, onLongPress = { hold?.invoke() })
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.size(dot).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(1.5.dp).background(color, CircleShape))
    }
}
