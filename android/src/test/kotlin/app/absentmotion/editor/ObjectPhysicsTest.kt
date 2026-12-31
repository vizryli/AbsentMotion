package app.absentmotion.editor

import app.absentmotion.model.COLLIDER_EFFECT
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.Scene
import app.absentmotion.model.XmlNode
import app.absentmotion.model.withKeyframes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ObjectPhysicsTest {
    private fun prop(name: String, value: String, type: String = "float") =
        XmlNode("property", mapOf("name" to name, "type" to type, "value" to value))

    private fun physics(vararg values: Pair<String, String>) =
        XmlNode("effect", mapOf("id" to OBJECT_PHYSICS_EFFECT), values.map { (k, v) -> prop(k, v, if (v == "true" || v == "false") "bool" else "float") })

    private fun collider(shape: Int, width: Float, height: Float, fit: Boolean = false, outline: String? = null) =
        XmlNode("effect", mapOf("id" to COLLIDER_EFFECT), listOfNotNull(
            prop("shape", "$shape"), prop("width", "$width"), prop("height", "$height"),
            prop("fit", "$fit", "bool"), outline?.let { prop("outline", it, "text") },
        ))

    private fun box(id: Long, x: Float, y: Float, half: Float = 20f, shape: String = ".rect", vararg effects: XmlNode) =
        Layer(XmlNode("shape", mapOf("id" to "$id", "s" to shape, "startTime" to "0", "endTime" to "6000"), effects.toList()))
            .withTransform("location", x, y, 0f).withProp("size", "vec2", half, half)

    private fun scene(vararg layers: Layer) =
        Scene(Scene.create("Objects", 1000, 1000, 30, 0).node.with("totalTime", "6000").copy(children = layers.map { it.node }))

    private fun world(scene: Scene) = buildObjectWorld(scene, scene.objectPhysicsLayers()) { _, _ -> null }

    private fun track(scene: Scene, id: Long, until: Int = 6000, step: Int = 10): List<Float> {
        val w = world(scene)
        return (step..until step step).map { ms -> w.worldPlace(id, ms)?.y ?: scene.place(scene.layer(id)!!, ms).y }
    }

    private val noEdges = arrayOf("screenEdges" to "false", "floor" to "true", "floorY" to "0.8")

    @Test fun beforeStartTheLayerFollowsItsKeyframes() {
        val s = scene(box(1, 500f, 200f, 20f, ".rect", physics("startTime" to "1", *noEdges)))
        val w = world(s)
        assertNull(w.worldPlace(1, 500))
        assertNull(w.worldPlace(1, 1000))
        val later = w.worldPlace(1, 1500)
        assertNotNull(later)
        assertTrue(later!!.y > 200f)
        assertEquals(500f, later.x, 0.01f)
    }

    @Test fun zeroBounceDoesNotRebound() {
        val ys = track(scene(box(1, 500f, 200f, 20f, ".rect", physics("bounce" to "0", *noEdges))), 1)
        val deepest = ys.indexOfFirst { it >= ys.max() - 0.5f }
        assertEquals(780f, ys.max(), 2f)
        for (y in ys.drop(deepest)) assertTrue("rebounded to $y", y > ys.max() - 2f)
    }

    @Test fun fullBounceKeepsMostOfItsHeight() {
        val ys = track(scene(box(1, 500f, 200f, 20f, ".rect", physics("bounce" to "1", "hitbox" to "2", *noEdges))), 1, until = 4000, step = 5)
        val first = ys.indexOfFirst { it >= 775f }
        assertTrue(first > 0)
        val after = ys.drop(first + 10)
        val back = after.indexOfFirst { it >= 775f }.let { if (it < 0) after.size else it }
        val peak = after.take(back).minOrNull() ?: 780f
        val kept = (780f - peak) / (780f - 200f)
        assertTrue("kept $kept of its height", kept > 0.75f)
    }

    @Test fun hitboxChangesTheLandingPoint() {
        fun rest(vararg extra: Pair<String, String>) = track(scene(box(1, 500f, 200f, 20f, ".rect", physics("bounce" to "0", *noEdges, *extra))), 1).last()
        val plain = rest()
        val shifted = rest("hitbox" to "1", "hitOffsetY" to "30")
        val tall = rest("hitbox" to "1", "hitHeight" to "2")
        assertEquals(780f, plain, 2f)
        assertEquals(plain - 30f, shifted, 2f)
        assertEquals(plain - 20f, tall, 2f)
    }

    private fun inside(outline: FloatArray, x: Float, y: Float): Boolean {
        var hit = false
        val n = outline.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = outline[2 * i]
            val yi = outline[2 * i + 1]
            val xj = outline[2 * j]
            val yj = outline[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) hit = !hit
            j = i
        }
        return hit
    }

    @Test fun every2dColliderShapeBlocks() {
        val shapes = listOf(
            collider(0, 400f, 40f),
            collider(1, 400f, 400f),
            collider(2, 400f, 400f),
            collider(0, 10f, 10f, fit = true, outline = "200,20,-200,-20,200,-20,200,20,-200,20"),
        )
        for ((i, c) in shapes.withIndex()) {
            val wall = Layer(XmlNode("nullobj", mapOf("id" to "9", "startTime" to "0", "endTime" to "6000"), listOf(c)))
                .withTransform("location", 500f, 700f, 0f).withProp("size", "vec2", 200f, 20f)
            val s = scene(box(1, 510f, 200f, 20f, ".rect", physics("bounce" to "0", "screenEdges" to "false", "hitbox" to "2")), wall)
            val outline = s.colliderOutline(s.layer(9)!!, c, 0)
            val w = world(s)
            var touched = false
            for (ms in 10..4000 step 5) {
                val p = w.worldPlace(1, ms)!!
                assertTrue("shape $i let it inside at $ms (${p.x}, ${p.y})", !inside(outline, p.x, p.y))
                if (abs(p.x - 510f) > 1f || (ms > 3000 && p.y < 700f)) touched = true
            }
            assertTrue("shape $i never touched", touched)
        }
    }

    @Test fun collidersOnlyCountWhileOnTheTimeline() {
        val late = Layer(XmlNode("nullobj", mapOf("id" to "9", "startTime" to "3000", "endTime" to "6000"), listOf(collider(0, 400f, 40f))))
            .withTransform("location", 500f, 700f, 0f)
        val ys = track(scene(box(1, 500f, 200f, 20f, ".rect", physics("bounce" to "0", *noEdges)), late), 1, until = 2900)
        assertEquals(780f, ys.last(), 2f)
    }

    @Test fun movingCollidersCarryObjects() {
        val keys = XmlNode("location").withKeyframes(listOf(Keyframe(0f, "500,900,0"), Keyframe(0.5f, "500,500,0")))
        val lift = Layer(XmlNode("nullobj", mapOf("id" to "9", "startTime" to "0", "endTime" to "6000"), listOf(collider(0, 400f, 40f))))
            .withElement(PropRef.Location, keys)
        val s = scene(box(1, 500f, 700f, 20f, ".rect", physics("bounce" to "0", "screenEdges" to "false", "gravity" to "20")), lift)
        val y = world(s).worldPlace(1, 3500)!!.y
        assertEquals(460f, y, 4f)
    }

    @Test fun fastObjectsDoNotPassThroughThinColliders() {
        val thin = Layer(XmlNode("nullobj", mapOf("id" to "9", "startTime" to "0", "endTime" to "6000"), listOf(collider(0, 600f, 4f))))
            .withTransform("location", 500f, 600f, 0f)
        val ys = track(scene(box(1, 500f, 200f, 10f, ".rect", physics("bounce" to "0", "screenEdges" to "false", "startSpeedY" to "10000")), thin), 1, until = 2000, step = 5)
        for (y in ys) assertTrue("tunnelled to $y", y < 600f)
    }

    @Test fun objectsCollideWithEachOther() {
        val s = scene(
            box(1, 500f, 600f, 20f, ".rect", physics("bounce" to "0", *noEdges)),
            box(2, 500f, 200f, 20f, ".rect", physics("bounce" to "0", *noEdges)),
        )
        val w = world(s)
        val bottom = w.worldPlace(1, 5000)!!.y
        val top = w.worldPlace(2, 5000)!!.y
        assertEquals(780f, bottom, 2f)
        assertEquals(740f, top, 3f)
        val apart = scene(
            box(1, 500f, 600f, 20f, ".rect", physics("bounce" to "0", *noEdges)),
            box(2, 500f, 200f, 20f, ".rect", physics("bounce" to "0", "collideObjects" to "false", *noEdges)),
        )
        assertEquals(780f, world(apart).worldPlace(2, 5000)!!.y, 2f)
    }

    @Test fun rerunsAndScrubbingMatchPlaying() {
        fun make() = scene(
            box(1, 400f, 100f, 25f, ".rect", physics("bounce" to "0.6", "startSpin" to "90")),
            box(2, 520f, 300f, 30f, ".circle", physics("bounce" to "0.4", "hitbox" to "2", "startSpeedX" to "-300")),
        )
        val times = (0..5900 step 33).toList()
        val a = world(make())
        val playing = times.flatMap { ms -> listOf(1L, 2L).map { a.worldPlace(it, ms) } }
        val b = world(make())
        val scrubbed = times.reversed().flatMap { ms -> listOf(2L, 1L).map { b.worldPlace(it, ms) } }.reversed()
        val c = world(make())
        val shuffled = times.shuffled(java.util.Random(7)).associateWith { ms -> listOf(1L, 2L).map { c.worldPlace(it, ms) } }
        assertEquals(playing, scrubbed)
        assertEquals(playing, times.flatMap { shuffled.getValue(it) })
    }

    @Test fun twentyObjectsSimulateQuickly() {
        val layers = (0 until 20).map { i -> box(100L + i, 100f + (i % 5) * 180f, 100f + (i / 5) * 120f, 25f, ".rect", physics("bounce" to "0.5")) }
        val s = scene(*layers.toTypedArray())
        val started = System.nanoTime()
        val w = world(s)
        for (ms in 0..6000 step 33) for (l in layers) w.worldPlace(l.id, ms)
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("took $seconds s", seconds < 20.0)
    }

    @Test fun cachePosesLayersAndClearsThemWhenPhysicsStops() {
        val s = scene(box(1, 500f, 200f, 20f, ".rect", physics("startTime" to "1")))
        val poses = HashMap<Long, FloatArray?>()
        val cache = ObjectPhysicsCache()
        cache.apply(s, 2000, { id, pose -> poses[id] = pose; true }, { _, _ -> null })
        assertNotNull(poses[1])
        assertTrue(poses[1]!![1] > 200f)
        cache.apply(s, 500, { id, pose -> poses[id] = pose; true }, { _, _ -> null })
        assertNull(poses[1])
        assertTrue(hasTextPhysics(s.node))
    }

    @Test fun ownPoseIsParentRelative() {
        val parent = box(5, 100f, 100f).withTransform("rotation", 0f)
        val child = box(1, 50f, 0f, 20f, ".rect", physics(*noEdges)).let { it.copy(node = it.node.with("parent", "5")) }
        val s = scene(parent, child)
        val w = world(s)
        val place = w.worldPlace(1, 2000)!!
        val own = s.objectOwnPose(s.layer(1)!!, place, 2000)!!
        assertArrayEquals(floatArrayOf(place.x - 100f, place.y - 100f), floatArrayOf(own[0], own[1]), 0.05f)
    }

    @Test fun objectsTipAndRollOnSlopes() {
        val slope = Layer(XmlNode("nullobj", mapOf("id" to "9", "startTime" to "0", "endTime" to "6000"), listOf(collider(0, 800f, 30f))))
            .withTransform("location", 500f, 600f, 0f).withTransform("rotation", 25f)
        val s = scene(box(1, 500f, 200f, 40f, ".rect", physics("bounce" to "0.2")), slope)
        val w = world(s)
        val turned = (100..4000 step 50).maxOf { ms -> abs(w.worldPlace(1, ms)!!.rot) }
        assertTrue("turned only $turned degrees", turned > 20f)
    }

    @Test fun tiltedObjectsSettleOnAFlatSide() {
        val s = scene(box(1, 500f, 200f, 40f, ".rect", physics("bounce" to "0", *noEdges)).withTransform("rotation", 30f))
        val rot = world(s).worldPlace(1, 5000)!!.rot
        val off = abs(rot - 90f * Math.round(rot / 90f))
        assertTrue("still at $rot degrees", off < 3f)
    }

    @Test fun textPhysicsLettersLandOnObjects() {
        fun drop(withObject: Boolean): Float {
            val effect = XmlNode("effect", mapOf("id" to TEXT_PHYSICS_EFFECT), listOf(prop("startTime", "0"), prop("bounce", "0"), prop("spin", "0"), prop("solidUntilImpact", "false", "bool")))
            val text = Layer(XmlNode("text", mapOf("id" to "7", "startTime" to "0", "endTime" to "6000"), listOf(effect))).withTransform("location", 500f, 100f, 0f)
            val layers = if (withObject) listOf(box(1, 500f, 500f, 100f, ".rect", physics("static" to "true")), text) else listOf(text)
            var out: FloatArray? = null
            PhysicsTextCache().apply(scene(*layers.toTypedArray()), 3000, { _, _ -> null }, { _, _ -> floatArrayOf(0f, -10f, -10f, 10f, 10f) }, { _, v -> out = v; true })
            return out!![1]
        }
        val open = drop(false)
        val blocked = drop(true)
        assertTrue("fell only $open", open > 700f)
        assertEquals(290f, blocked, 15f)
    }
}
