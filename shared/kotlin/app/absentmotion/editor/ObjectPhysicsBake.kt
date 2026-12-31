package app.absentmotion.editor

import android.content.Context
import app.absentmotion.model.Keyframe
import app.absentmotion.model.PropRef
import app.absentmotion.model.effectProperty
import app.absentmotion.model.effects
import app.absentmotion.model.formatFloats
import app.absentmotion.model.keyframes
import app.absentmotion.model.withEffect
import app.absentmotion.model.withEffectProperty
import app.absentmotion.model.withKeyframes
import app.absentmotion.model.XmlNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun EditorState.bakeObjectPhysics(layerId: Long): Boolean {
    val scene = scene
    val layer = scene.layer(layerId) ?: return false
    val index = layer.objectPhysicsIndex()
    if (index < 0) return false
    val world = ObjectPhysicsStore.peek(scene) ?: buildObjectWorld(scene, scene.objectPhysicsLayers()) { _, _ -> null }
    val first = scene.firstShownFrame(layer.startTime)
    val last = scene.lastShownFrame(layer.endTime)
    if (last < first) return false
    val locations = ArrayList<Keyframe>()
    val turns = ArrayList<Keyframe>()
    for (frame in first..last) {
        val ms = scene.frameTime(frame)
        val place = world.worldPlace(layerId, ms) ?: continue
        val pose = scene.objectOwnPose(layer, place, ms) ?: continue
        val at = layer.at(ms, scene.fps)
        val z = at.location.getOrElse(2) { 0f }
        locations.add(Keyframe(at.t, formatFloats(floatArrayOf(pose[0], pose[1], z)), "linear"))
        turns.add(Keyframe(at.t, formatFloats(floatArrayOf(pose[2])), "linear"))
    }
    if (locations.isEmpty()) return false
    val from = locations.first().t
    edit { s ->
        s.update(layerId) { l ->
            val loc = l.element(PropRef.Location) ?: XmlNode("location")
            val rot = l.element(PropRef.Rotation) ?: XmlNode("rotation")
            fun kept(node: XmlNode): List<Keyframe> = node.keyframes.filter { it.t < from }
            val baked = l.withElement(PropRef.Location, loc.withKeyframes(kept(loc) + locations))
                .withElement(PropRef.Rotation, rot.withKeyframes(kept(rot) + turns))
            val i = baked.objectPhysicsIndex()
            if (i < 0) baked else baked.withEffect(i) { it.withEffectProperty("baked", "bool", "true", l.t, l.snap) }
        }
    }
    endGesture()
    return true
}

internal suspend fun EditorState.fitObjectHitbox(context: Context, layerId: Long) {
    val layer = scene.layer(layerId) ?: return
    val fill = layer.mediaFill ?: return
    if (fill.video) return
    val effect = layer.objectPhysicsEffect() ?: return
    if (effect.effectProperty("outline") != null) return
    val ms = sampleMs
    val outline = withContext(Dispatchers.IO) { layer.at(ms, scene.fps).fitOutline(context, ms, scene.fps) } ?: return
    edit("object-hitbox-fit") { s ->
        s.update(layerId) { l ->
            val i = l.objectPhysicsIndex()
            if (i < 0 || l.effects[i].effectProperty("outline") != null) l
            else l.withEffect(i) { it.withEffectProperty("outline", "text", outline, l.t, l.snap) }
        }
    }
    endGesture()
}
