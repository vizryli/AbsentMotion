package app.absentmotion.editor

import app.absentmotion.model.Contour
import app.absentmotion.model.Layer
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.effectProperty
import app.absentmotion.model.effects
import app.absentmotion.model.finiteFloat
import app.absentmotion.model.keyframes
import app.absentmotion.model.parseSvgPath
import app.absentmotion.model.valueAt
import app.absentmotion.model.withHoles
import app.absentmotion.physics.ObjectBodySpec
import app.absentmotion.physics.ObjectColliderSpec
import app.absentmotion.physics.ObjectPhysicsSimulation
import app.absentmotion.physics.PVertex
import app.absentmotion.physics.PhysicsContour
import app.absentmotion.physics.PhysicsPose
import app.absentmotion.physics.physicsMesh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal object HitboxMode {
    const val Auto = 0
    const val Box = 1
    const val Circle = 2
    const val Triangle = 3
    const val Polygon = 4
}

internal data class HitFrame(
    val cx: Double,
    val cy: Double,
    val ox: Double,
    val oy: Double,
    val sw: Double,
    val sh: Double,
    val rot: Double,
    val hw: Double,
    val hh: Double,
) {
    private val cs = cos(Math.toRadians(rot))
    private val sn = sin(Math.toRadians(rot))

    fun fromUnit(ux: Double, uy: Double): PVertex {
        val x = ux * hw * sw
        val y = uy * hh * sh
        return PVertex(cx + ox + x * cs - y * sn, cy + oy + x * sn + y * cs)
    }

    fun toUnit(lx: Double, ly: Double): PVertex {
        val dx = lx - cx - ox
        val dy = ly - cy - oy
        val x = dx * cs + dy * sn
        val y = -dx * sn + dy * cs
        return PVertex(x / (hw * sw).coerceAtLeast(1e-6), y / (hh * sh).coerceAtLeast(1e-6))
    }

    val center: PVertex get() = PVertex(cx + ox, cy + oy)
}

internal data class ObjectHitbox(
    val mode: Int,
    val frame: HitFrame,
    val parts: List<List<PVertex>>,
    val outlines: List<List<PVertex>>,
    val points: List<PVertex>,
)

internal fun Layer.objectPhysicsEffect(): XmlNode? =
    effects.lastOrNull { it["id"] == OBJECT_PHYSICS_EFFECT && it["hidden"] != "true" }

internal fun Layer.objectPhysicsIndex(): Int =
    effects.indexOfLast { it["id"] == OBJECT_PHYSICS_EFFECT && it["hidden"] != "true" }

private val ObjectPhysicsSkipKinds = setOf("audio", "camera", "light", "nullobj")

internal fun Scene.objectPhysicsLayers(): List<Layer> =
    layers.filter { !it.hidden && it.kind !in ObjectPhysicsSkipKinds && it.objectPhysicsEffect() != null }

private fun number(effect: XmlNode, name: String, fallback: Float): Float {
    val raw = effect.effectProperty(name)?.valueAt(0f) ?: return fallback
    return when (raw) {
        "true" -> 1f
        "false" -> 0f
        else -> raw.toFloatOrNull()?.takeIf { it.isFinite() } ?: fallback
    }
}

private fun flag(effect: XmlNode, name: String, fallback: Boolean): Boolean {
    val raw = effect.effectProperty(name)?.valueAt(0f) ?: return fallback
    return raw == "true" || raw.toFloatOrNull()?.let { it >= 0.5f } == true
}

internal fun objectPolygonPoints(effect: XmlNode): List<PVertex> {
    val values = effect.effectProperty("points")?.valueAt(0f)?.split(',')?.mapNotNull { it.trim().finiteFloat() }.orEmpty()
    if (values.size >= 6 && values.size % 2 == 0) return List(values.size / 2) { PVertex(values[2 * it].toDouble(), values[2 * it + 1].toDouble()) }
    return List(5) { i ->
        val a = -PI / 2 + i * 2 * PI / 5
        PVertex(cos(a), sin(a))
    }
}

private fun imageHull(layer: Layer, effect: XmlNode): List<PVertex>? {
    if (layer.mediaFill == null) return null
    val values = effect.effectProperty("outline")?.valueAt(0f)?.split(',')?.map { it.trim().finiteFloat() ?: return null } ?: return null
    if (values.size < 8 || values.size % 2 != 0) return null
    val size = layer.prop("size")
    val sx = if (values[0] > 0f && size != null) abs(size[0]) / values[0] else 1f
    val sy = if (values[1] > 0f && size != null && size.size > 1) abs(size[1]) / values[1] else 1f
    return List(values.size / 2 - 1) { i -> PVertex(values[2 + 2 * i] * sx.toDouble(), values[3 + 2 * i] * sy.toDouble()) }
}

private fun signedArea(poly: List<PVertex>): Double {
    var area = 0.0
    for (i in poly.indices) {
        val a = poly[i]
        val b = poly[(i + 1) % poly.size]
        area += a.x * b.y - b.x * a.y
    }
    return area / 2
}

private fun isConvex(poly: List<PVertex>): Boolean {
    if (poly.size < 3) return false
    var sign = 0
    for (i in poly.indices) {
        val a = poly[i]
        val b = poly[(i + 1) % poly.size]
        val c = poly[(i + 2) % poly.size]
        val z = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        if (abs(z) < 1e-9) continue
        val s = if (z > 0) 1 else -1
        if (sign == 0) sign = s else if (s != sign) return false
    }
    return sign != 0
}

internal fun objectHitbox(layer: Layer, effect: XmlNode, timeMs: Int, fps: Int, textOutline: List<Contour>? = null): ObjectHitbox? {
    val mode = number(effect, "hitbox", 0f).roundToInt().coerceIn(0, 4)
    val hull = imageHull(layer, effect)
    val contours = if (hull != null) listOf(PhysicsContour(hull)) else runCatching { collisionContours(layer, 1.0, 1.0, 2, timeMs, fps, textOutline)?.first }.getOrNull()
    val points = contours?.filter { !it.hole }?.flatMap { it.points }.orEmpty().filter { it.x.isFinite() && it.y.isFinite() }
    val size = layer.prop("size")
    val (l, t, r, b) = if (points.size >= 3) listOf(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    else {
        val w = abs(size?.getOrNull(0) ?: 50f).toDouble().coerceAtLeast(1.0)
        val h = abs(size?.getOrNull(1) ?: 50f).toDouble().coerceAtLeast(1.0)
        listOf(-w, -h, w, h)
    }
    val frame = HitFrame(
        cx = (l + r) / 2,
        cy = (t + b) / 2,
        ox = number(effect, "hitOffsetX", 0f).toDouble(),
        oy = number(effect, "hitOffsetY", 0f).toDouble(),
        sw = number(effect, "hitWidth", 1f).toDouble().coerceIn(0.01, 10.0),
        sh = number(effect, "hitHeight", 1f).toDouble().coerceIn(0.01, 10.0),
        rot = number(effect, "hitRotation", 0f).toDouble(),
        hw = ((r - l) / 2).coerceAtLeast(0.5),
        hh = ((b - t) / 2).coerceAtLeast(0.5),
    )
    fun unitOf(p: PVertex) = PVertex((p.x - frame.cx) / frame.hw, (p.y - frame.cy) / frame.hh)
    fun convexParts(poly: List<PVertex>): List<List<PVertex>> =
        if (isConvex(poly)) listOf(if (signedArea(poly) < 0) poly.asReversed() else poly)
        else physicsMesh(listOf(PhysicsContour(poly)), 2)?.parts.orEmpty()
    return when (mode) {
        HitboxMode.Auto -> {
            if (contours == null || points.size < 3) {
                val box = listOf(PVertex(-1.0, -1.0), PVertex(1.0, -1.0), PVertex(1.0, 1.0), PVertex(-1.0, 1.0)).map { frame.fromUnit(it.x, it.y) }
                return ObjectHitbox(mode, frame, listOf(box), listOf(box), emptyList())
            }
            val moved = contours.map { c -> c.copy(points = c.points.map { p -> unitOf(p).let { u -> frame.fromUnit(u.x, u.y) } }) }
            val parts = if (moved.size == 1 && !moved[0].hole && isConvex(moved[0].points)) convexParts(moved[0].points)
            else physicsMesh(moved, 2)?.parts.orEmpty()
            if (parts.isEmpty()) return null
            ObjectHitbox(mode, frame, parts, moved.filter { !it.hole }.map { it.points }, emptyList())
        }
        else -> {
            val unit = when (mode) {
                HitboxMode.Box -> listOf(PVertex(-1.0, -1.0), PVertex(1.0, -1.0), PVertex(1.0, 1.0), PVertex(-1.0, 1.0))
                HitboxMode.Circle -> List(24) { i -> PVertex(cos(i * 2 * PI / 24), sin(i * 2 * PI / 24)) }
                HitboxMode.Triangle -> listOf(PVertex(0.0, -1.0), PVertex(1.0, 1.0), PVertex(-1.0, 1.0))
                else -> objectPolygonPoints(effect)
            }
            val poly = unit.map { frame.fromUnit(it.x, it.y) }
            val parts = convexParts(poly)
            if (parts.isEmpty()) return null
            ObjectHitbox(mode, frame, parts, listOf(poly), if (mode == HitboxMode.Polygon) unit else emptyList())
        }
    }
}

private fun originOf(p: Place): PhysicsPose {
    val r = Math.toRadians(p.rot.toDouble())
    val cs = cos(r)
    val sn = sin(r)
    return PhysicsPose(
        p.x - (p.px * p.sx * cs - p.py * p.sy * sn),
        p.y - (p.px * p.sx * sn + p.py * p.sy * cs),
        p.rot.toDouble(),
    )
}

private val MovingNames = setOf("location", "rotation", "scale", "pivot")

private fun Scene.movesOnTimeline(layer: Layer): Boolean =
    chain(layer).any { node -> node.node.child("transform")?.children.orEmpty().any { it.name in MovingNames && it.keyframes.isNotEmpty() } }

internal class ObjectEntry(val id: Long, val px: Float, val py: Float, val sx: Float, val sy: Float, val hitbox: ObjectHitbox)

internal class ObjectWorld(val simulation: ObjectPhysicsSimulation, val entries: Map<Long, ObjectEntry>) {
    fun hitbox(id: Long): ObjectHitbox? = entries[id]?.hitbox

    fun worldPlace(id: Long, timeMs: Int): Place? {
        val entry = entries[id] ?: return null
        val pose = simulation.sample(id, timeMs.toDouble()) ?: return null
        val r = Math.toRadians(pose.angle)
        val dx = entry.px * entry.sx
        val dy = entry.py * entry.sy
        return Place(
            (pose.x + dx * cos(r) - dy * sin(r)).toFloat(),
            (pose.y + dx * sin(r) + dy * cos(r)).toFloat(),
            entry.px,
            entry.py,
            entry.sx,
            entry.sy,
            pose.angle.toFloat(),
        )
    }
}

internal fun Scene.objectOwnPose(layer: Layer, world: Place, timeMs: Int): FloatArray? {
    val parent = chain(layer).getOrNull(1)
    val own = if (parent == null) world else decompose(world, place(parent, timeMs), layer.pull(timeMs, fps)) ?: return null
    if (!own.x.isFinite() || !own.y.isFinite() || !own.rot.isFinite()) return null
    return floatArrayOf(own.x, own.y, own.rot)
}

internal fun buildObjectWorld(scene: Scene, objects: List<Layer>, layerOutline: (Long, Double) -> String?): ObjectWorld {
    val specs = ArrayList<ObjectBodySpec>()
    val entries = HashMap<Long, ObjectEntry>()
    val height = scene.height.coerceAtLeast(1).toDouble()
    for (layer in objects) {
        val effect = layer.objectPhysicsEffect() ?: continue
        val start = layer.startTime.toDouble()
        val end = layer.endTime.toDouble()
        val physicsStart = start + number(effect, "startTime", 0f).toDouble().coerceAtLeast(0.0) * 1000.0
        val ms = physicsStart.coerceIn(start, end).roundToInt()
        val place = scene.place(layer, ms)
        if (!place.x.isFinite() || !place.y.isFinite() || abs(place.sx) < 1e-4f || abs(place.sy) < 1e-4f) continue
        val at = layer.at(ms, scene.fps)
        val text = if (layer.kind == "text") runCatching {
            layerOutline(layer.id, ms.toDouble())?.takeIf { it.length <= 200_000 }?.let { parseSvgPath(it).withHoles() }
        }.getOrNull() else null
        val hitbox = objectHitbox(at, effect, ms, scene.fps, text) ?: continue
        val sx = place.sx.toDouble()
        val sy = place.sy.toDouble()
        val parts = hitbox.parts.map { part -> part.map { PVertex(it.x * sx, it.y * sy) } }
        entries[layer.id] = ObjectEntry(layer.id, place.px, place.py, place.sx, place.sy, hitbox)
        specs.add(
            ObjectBodySpec(
                id = layer.id,
                parts = parts,
                startMs = start,
                endMs = end,
                physicsStartMs = physicsStart,
                poseAt = { t -> originOf(scene.place(layer, t.roundToInt())) },
                gravity = number(effect, "gravity", 9.8f).toDouble(),
                gravityAngleDeg = number(effect, "gravityAngle", 90f).toDouble(),
                bounce = number(effect, "bounce", 0.5f).toDouble(),
                friction = number(effect, "friction", 0.5f).toDouble(),
                density = number(effect, "density", 1f).toDouble(),
                startVx = number(effect, "startSpeedX", 0f).toDouble(),
                startVy = number(effect, "startSpeedY", 0f).toDouble(),
                startSpinDeg = number(effect, "startSpin", 0f).toDouble(),
                airDrag = number(effect, "airDrag", 0f).toDouble(),
                spinDrag = number(effect, "spinDrag", 0f).toDouble(),
                lockRotation = flag(effect, "lockRotation", false),
                static = flag(effect, "static", false) || flag(effect, "baked", false),
                screenEdges = flag(effect, "screenEdges", true),
                floor = flag(effect, "floor", false),
                floorY = number(effect, "floorY", 0.9f).toDouble() * height,
                collideObjects = flag(effect, "collideObjects", true),
            ),
        )
    }
    val objectIds = objects.map { it.id }.toSet()
    val colliders = ArrayList<ObjectColliderSpec>()
    for (col in scene.layers) {
        if (col.hidden || col.id in objectIds) continue
        val effects = col.enabledColliders()
        if (effects.isEmpty()) continue
        val ms = col.startTime
        val p0 = scene.place(col, ms)
        if (!p0.x.isFinite() || !p0.y.isFinite() || !p0.rot.isFinite() || abs(p0.sx) < 1e-4f || abs(p0.sy) < 1e-4f) continue
        val origin = originOf(p0)
        val r = Math.toRadians(origin.angle)
        val cs = cos(r)
        val sn = sin(r)
        val parts = effects.mapNotNull { e ->
            val outline = scene.colliderOutline(col, e, ms)
            if (outline.size < 6) return@mapNotNull null
            List(outline.size / 2) { i ->
                val dx = outline[2 * i] - origin.x
                val dy = outline[2 * i + 1] - origin.y
                PVertex(dx * cs + dy * sn, -dx * sn + dy * cs)
            }.takeIf { pts -> pts.all { it.x.isFinite() && it.y.isFinite() } }
        }
        if (parts.isEmpty()) continue
        colliders.add(
            ObjectColliderSpec(
                parts = parts,
                startMs = col.startTime.toDouble(),
                endMs = col.endTime.toDouble(),
                poseAt = { t -> originOf(scene.place(col, t.roundToInt())) },
                moving = scene.movesOnTimeline(col),
            ),
        )
    }
    return ObjectWorld(ObjectPhysicsSimulation(scene.width.toDouble(), scene.height.toDouble(), specs, colliders), entries)
}

internal object ObjectPhysicsStore {
    private data class Key(val width: Int, val height: Int, val fps: Int, val nodes: List<XmlNode>)

    val version = MutableStateFlow(0)
    private val worlds = object : LinkedHashMap<Key, ObjectWorld>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ObjectWorld>): Boolean = size > 3
    }

    private fun keyOf(scene: Scene, objects: List<Layer>): Key {
        val nodes = ArrayList<XmlNode>()
        val seen = HashSet<Long>()
        for (layer in objects + scene.layers.filter { !it.hidden && it.enabledColliders().isNotEmpty() }) {
            for (link in scene.chain(layer)) if (seen.add(link.id)) nodes.add(link.node)
        }
        return Key(scene.width, scene.height, scene.fps, nodes)
    }

    fun world(scene: Scene, layerOutline: (Long, Double) -> String?): ObjectWorld? {
        val objects = scene.objectPhysicsLayers()
        if (objects.isEmpty()) return null
        val key = keyOf(scene, objects)
        synchronized(this) { worlds[key]?.let { return it } }
        val built = buildObjectWorld(scene, objects, layerOutline)
        val kept = synchronized(this) { worlds[key] ?: built.also { worlds[key] = it } }
        if (kept === built) version.value = version.value + 1
        return kept
    }

    fun peek(scene: Scene): ObjectWorld? {
        val objects = scene.objectPhysicsLayers()
        if (objects.isEmpty()) return null
        val key = keyOf(scene, objects)
        return synchronized(this) { worlds[key] }
    }

    @Synchronized
    fun clear() {
        worlds.clear()
    }
}

internal class ObjectPhysicsCache {
    private val posed = HashSet<Long>()

    @Synchronized
    fun reset() {
        posed.clear()
    }

    @Synchronized
    fun apply(scene: Scene, timeMs: Int, setLayerPose: (Long, FloatArray?) -> Boolean, layerOutline: (Long, Double) -> String?) {
        val world = runCatching { ObjectPhysicsStore.world(scene, layerOutline) }.getOrNull()
        val now = HashSet<Long>()
        if (world != null) {
            for (layer in scene.objectPhysicsLayers()) {
                val place = runCatching { world.worldPlace(layer.id, timeMs) }.getOrNull() ?: continue
                val pose = scene.objectOwnPose(layer, place, timeMs) ?: continue
                setLayerPose(layer.id, pose)
                now += layer.id
            }
        }
        for (id in posed) if (id !in now) setLayerPose(id, null)
        posed.clear()
        posed += now
    }
}

internal fun Scene.objectPhysicsPlace(layer: Layer, timeMs: Int): Place? =
    ObjectPhysicsStore.peek(this)?.worldPlace(layer.id, timeMs)
