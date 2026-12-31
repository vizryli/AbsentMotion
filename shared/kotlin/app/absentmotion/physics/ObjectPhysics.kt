package app.absentmotion.physics

import org.dyn4j.collision.Filter
import org.dyn4j.collision.continuous.TimeOfImpact
import org.dyn4j.collision.narrowphase.Gjk
import org.dyn4j.collision.narrowphase.Penetration
import org.dyn4j.collision.narrowphase.Separation
import org.dyn4j.dynamics.Body
import org.dyn4j.dynamics.BodyFixture
import org.dyn4j.dynamics.ContinuousDetectionMode
import org.dyn4j.geometry.Convex
import org.dyn4j.geometry.Geometry
import org.dyn4j.geometry.MassType
import org.dyn4j.geometry.Polygon
import org.dyn4j.geometry.Transform
import org.dyn4j.geometry.Vector2
import org.dyn4j.world.ValueMixer
import org.dyn4j.world.World
import org.dyn4j.world.listener.TimeOfImpactListenerAdapter
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal data class ObjectBodySpec(
    val id: Long,
    val parts: List<List<PVertex>>,
    val startMs: Double,
    val endMs: Double,
    val physicsStartMs: Double,
    val poseAt: (Double) -> PhysicsPose,
    val gravity: Double = 9.8,
    val gravityAngleDeg: Double = 90.0,
    val bounce: Double = 0.5,
    val friction: Double = 0.5,
    val density: Double = 1.0,
    val startVx: Double = 0.0,
    val startVy: Double = 0.0,
    val startSpinDeg: Double = 0.0,
    val airDrag: Double = 0.0,
    val spinDrag: Double = 0.0,
    val lockRotation: Boolean = false,
    val static: Boolean = false,
    val screenEdges: Boolean = true,
    val floor: Boolean = false,
    val floorY: Double = 0.0,
    val collideObjects: Boolean = true,
)

internal data class ObjectColliderSpec(
    val parts: List<List<PVertex>>,
    val startMs: Double,
    val endMs: Double,
    val poseAt: (Double) -> PhysicsPose,
    val moving: Boolean,
)

private const val KindObject = 0
private const val KindEdge = 1
private const val KindFloor = 2
private const val KindCollider = 3
private const val WallFriction = 1.0e6
private const val SinkTolerance = 0.005

private class ObjectTag(val kind: Int, val owner: Long, val edges: Boolean, val floorY: Double, val objects: Boolean) : Filter {
    override fun isAllowed(filter: Filter): Boolean {
        val other = filter as? ObjectTag ?: return true
        if (kind != KindObject && other.kind != KindObject) return false
        if (kind == KindObject && other.kind == KindObject) return owner != other.owner && objects && other.objects
        val obj = if (kind == KindObject) this else other
        val wall = if (kind == KindObject) other else this
        return when (wall.kind) {
            KindEdge -> obj.edges
            KindFloor -> !obj.floorY.isNaN() && obj.floorY == wall.floorY
            else -> true
        }
    }
}

private object ObjectMixer : ValueMixer {
    override fun mixFriction(friction1: Double, friction2: Double): Double = min(friction1, friction2)
    override fun mixRestitution(restitution1: Double, restitution2: Double): Double = max(restitution1, restitution2)
    override fun mixRestitutionVelocity(restitutionVelocity1: Double, restitutionVelocity2: Double): Double = min(restitutionVelocity1, restitutionVelocity2)
}

private class ObjectState(val spec: ObjectBodySpec, val body: Body) {
    var inWorld = false
    var dynamic = false
    var angleDeg = 0.0
    var gx = 0.0
    var gy = 0.0
}

private class ColliderState(val spec: ObjectColliderSpec, val body: Body) {
    var inWorld = false
}

internal class ObjectPhysicsSimulation(
    width: Double,
    height: Double,
    objects: List<ObjectBodySpec>,
    colliders: List<ObjectColliderSpec>,
) {
    private val ppm = 100.0
    private val dt = 1.0 / 120.0
    private val world = World<Body>()
    private val states = ArrayList<ObjectState>()
    private val colliderStates = ArrayList<ColliderState>()
    private val index = HashMap<Long, Int>()
    private val snapshots = ArrayList<FloatArray>()
    private val t0: Double
    private var step = 0
    private val impacts = ArrayList<Pair<Body, Body>>()
    private val gjk = Gjk()

    init {
        world.setGravity(0.0, 0.0)
        world.valueMixer = ObjectMixer
        world.settings.continuousDetectionMode = ContinuousDetectionMode.ALL
        world.settings.velocityConstraintSolverIterations = 10
        world.settings.positionConstraintSolverIterations = 6
        world.settings.isAtRestDetectionEnabled = false
        world.addTimeOfImpactListener(object : TimeOfImpactListenerAdapter<Body>() {
            override fun collision(body1: Body, body2: Body, toi: TimeOfImpact): Boolean {
                if (!sinksIn(body1, body2, toi.time)) return false
                impacts.add(body1 to body2)
                return true
            }
        })
        t0 = objects.minOfOrNull { it.startMs } ?: 0.0
        val w = width.coerceAtLeast(1.0) / ppm
        val h = height.coerceAtLeast(1.0) / ppm
        if (objects.any { it.screenEdges }) {
            val edge = Body()
            val thick = 20.0
            for ((rw, rh, c) in arrayOf(
                Triple(w + thick * 2, thick, w * 0.5 to -thick * 0.5),
                Triple(w + thick * 2, thick, w * 0.5 to h + thick * 0.5),
                Triple(thick, h + thick * 2, -thick * 0.5 to h * 0.5),
                Triple(thick, h + thick * 2, w + thick * 0.5 to h * 0.5),
            )) {
                val rect = Geometry.createRectangle(rw, rh)
                rect.translate(c.first, c.second)
                wallFixture(edge, rect, ObjectTag(KindEdge, -1, false, Double.NaN, false))
            }
            edge.setMass(MassType.INFINITE)
            world.addBody(edge)
        }
        for (floorY in objects.filter { it.floor }.map { it.floorY }.distinct()) {
            val floorBody = Body()
            val thick = 20.0
            val rect = Geometry.createRectangle(w * 40 + 400, thick)
            rect.translate(w * 0.5, floorY / ppm + thick * 0.5)
            wallFixture(floorBody, rect, ObjectTag(KindFloor, -1, false, floorY, false))
            floorBody.setMass(MassType.INFINITE)
            world.addBody(floorBody)
        }
        for (c in colliders) {
            val body = Body()
            var added = 0
            for (part in c.parts) {
                val convex = convexOf(part) ?: continue
                wallFixture(body, convex, ObjectTag(KindCollider, -1, false, Double.NaN, false))
                added++
            }
            if (added == 0) continue
            body.setMass(MassType.INFINITE)
            place(body, c.poseAt(c.startMs.coerceAtLeast(t0)))
            colliderStates.add(ColliderState(c, body))
        }
        for (spec in objects) {
            val body = Body()
            val tag = ObjectTag(KindObject, spec.id, spec.screenEdges, if (spec.floor) spec.floorY else Double.NaN, spec.collideObjects)
            var added = 0
            for (part in spec.parts) {
                val convex = convexOf(part) ?: continue
                val fixture = BodyFixture(convex)
                fixture.density = spec.density.coerceIn(0.01, 100.0)
                fixture.friction = spec.friction.coerceIn(0.0, 10.0)
                fixture.restitution = spec.bounce.coerceIn(0.0, 1.0)
                fixture.restitutionVelocity = 0.5
                fixture.filter = tag
                body.addFixture(fixture)
                added++
            }
            if (added == 0) continue
            body.setMass(MassType.INFINITE)
            body.setBullet(true)
            body.setAtRestDetectionEnabled(false)
            body.linearDamping = spec.airDrag.coerceIn(0.0, 100.0)
            body.angularDamping = spec.spinDrag.coerceIn(0.0, 100.0)
            val state = ObjectState(spec, body)
            val g = spec.gravity.coerceIn(0.0, 50.0)
            val a = Math.toRadians(spec.gravityAngleDeg)
            state.gx = g * cos(a)
            state.gy = g * sin(a)
            index[spec.id] = states.size
            states.add(state)
        }
        sync(t0)
        snapshots.add(capture())
    }

    val ids: Set<Long> get() = index.keys

    private fun wallFixture(body: Body, convex: Convex, tag: ObjectTag) {
        val fixture = BodyFixture(convex)
        fixture.friction = WallFriction
        fixture.restitution = 0.0
        fixture.restitutionVelocity = 0.5
        fixture.filter = tag
        body.addFixture(fixture)
    }

    private fun convexOf(part: List<PVertex>): Convex? {
        if (part.size < 3) return null
        var area = 0.0
        for (i in part.indices) {
            val a = part[i]
            val b = part[(i + 1) % part.size]
            area += a.x * b.y - b.x * a.y
        }
        if (!area.isFinite() || abs(area) < 1e-4) return null
        val ordered = if (area < 0) part.asReversed() else part
        val points = ordered.map { Vector2(it.x / ppm, it.y / ppm) }.toTypedArray()
        return runCatching<Convex> { Polygon(*points) }.getOrNull()
            ?: runCatching<Convex> { Polygon(*hullOf(points)) }.getOrNull()
    }

    private fun hullOf(points: Array<Vector2>): Array<Vector2> {
        val sorted = points.sortedWith(compareBy<Vector2>({ it.x }, { it.y }))
        fun cross(o: Vector2, a: Vector2, b: Vector2) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
        val lower = ArrayList<Vector2>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 1e-12) lower.removeAt(lower.lastIndex)
            lower.add(p)
        }
        val upper = ArrayList<Vector2>()
        for (p in sorted.asReversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 1e-12) upper.removeAt(upper.lastIndex)
            upper.add(p)
        }
        return (lower.dropLast(1) + upper.dropLast(1)).toTypedArray()
    }

    private fun place(body: Body, pose: PhysicsPose) {
        body.transform.setTranslation(pose.x / ppm, pose.y / ppm)
        body.transform.setRotation(Math.toRadians(pose.angle))
    }

    private fun drive(body: Body, now: PhysicsPose, next: PhysicsPose) {
        place(body, now)
        body.setLinearVelocity((next.x - now.x) / (ppm * dt), (next.y - now.y) / (ppm * dt))
        body.angularVelocity = Math.toRadians(next.angle - now.angle) / dt
    }

    private fun sync(ms: Double) {
        val next = ms + dt * 1000.0
        for (c in colliderStates) {
            val active = ms >= c.spec.startMs && ms <= c.spec.endMs
            if (active != c.inWorld) {
                c.inWorld = active
                if (active) world.addBody(c.body) else world.removeBody(c.body)
            }
            if (!active) continue
            if (c.spec.moving) drive(c.body, c.spec.poseAt(ms), c.spec.poseAt(next))
        }
        for (s in states) {
            val active = ms >= s.spec.startMs && ms <= s.spec.endMs
            if (active != s.inWorld) {
                s.inWorld = active
                if (active) {
                    val pose = s.spec.poseAt(ms)
                    place(s.body, pose)
                    s.angleDeg = pose.angle
                    world.addBody(s.body)
                } else {
                    world.removeBody(s.body)
                }
            }
            if (!active) continue
            if (!s.dynamic && !s.spec.static && ms >= s.spec.physicsStartMs) {
                val pose = s.spec.poseAt(s.spec.physicsStartMs.coerceAtLeast(s.spec.startMs))
                place(s.body, pose)
                s.angleDeg = pose.angle
                s.body.setMass(if (s.spec.lockRotation) MassType.FIXED_ANGULAR_VELOCITY else MassType.NORMAL)
                s.body.setLinearVelocity(s.spec.startVx / ppm, s.spec.startVy / ppm)
                s.body.angularVelocity = if (s.spec.lockRotation) 0.0 else Math.toRadians(s.spec.startSpinDeg)
                s.dynamic = true
            }
            if (s.dynamic) {
                val v = s.body.linearVelocity
                s.body.setLinearVelocity(v.x + s.gx * dt, v.y + s.gy * dt)
            } else {
                val now = s.spec.poseAt(ms)
                drive(s.body, now, s.spec.poseAt(next))
                s.angleDeg = now.angle
            }
        }
    }

    private fun sinksIn(a: Body, b: Body, time: Double): Boolean {
        val at = Transform()
        a.previousTransform.lerp(a.transform, time, at)
        val bt = if (b.isDynamic) Transform().also { b.previousTransform.lerp(b.transform, time, it) } else b.transform
        val n = impactNormal(a, b, at, bt) ?: return false
        val va = a.linearVelocity
        val vb = b.linearVelocity
        val approach = (va.x - vb.x) * n.x + (va.y - vb.y) * n.y
        return approach * dt * (1.0 - time) >= SinkTolerance
    }

    private fun impactNormal(a: Body, b: Body, at: Transform = a.transform, bt: Transform = b.transform): Vector2? {
        val back = Transform(at)
        val relative = a.linearVelocity.difference(b.linearVelocity)
        if (relative.isZero) return null
        relative.normalize()
        back.translate(-relative.x * 0.01, -relative.y * 0.01)
        var best: Vector2? = null
        var nearest = Double.MAX_VALUE
        for (fa in a.fixtures) for (fb in b.fixtures) {
            if (!fa.filter.isAllowed(fb.filter)) continue
            val separation = Separation()
            if (gjk.distance(fa.shape, back, fb.shape, bt, separation)) {
                if (separation.distance < nearest) {
                    nearest = separation.distance
                    best = separation.normal.copy()
                }
            } else {
                val penetration = Penetration()
                if (gjk.detect(fa.shape, back, fb.shape, bt, penetration) && -penetration.depth < nearest) {
                    nearest = -penetration.depth
                    best = penetration.normal.copy()
                }
            }
        }
        return best
    }

    private fun stopAtImpact(a: Body, b: Body) {
        val n = impactNormal(a, b) ?: return
        val va = a.linearVelocity
        val vb = b.linearVelocity
        val approach = (va.x - vb.x) * n.x + (va.y - vb.y) * n.y
        if (approach <= 0.0) return
        val ia = a.mass.inverseMass
        val ib = b.mass.inverseMass
        if (ia + ib <= 0.0) return
        val bounce = max(a.fixtures.maxOf { it.restitution }, b.fixtures.maxOf { it.restitution })
        val e = if (approach > 0.5) bounce else 0.0
        val j = (1.0 + e) * approach / (ia + ib)
        a.setLinearVelocity(va.x - j * ia * n.x, va.y - j * ia * n.y)
        if (ib > 0.0) b.setLinearVelocity(vb.x + j * ib * n.x, vb.y + j * ib * n.y)
    }

    private fun capture(): FloatArray {
        val out = FloatArray(states.size * 3) { Float.NaN }
        for ((i, s) in states.withIndex()) {
            if (!s.inWorld) continue
            val t = s.body.transform
            if (s.dynamic) s.angleDeg = unwrap(s.angleDeg, Math.toDegrees(t.rotationAngle))
            out[i * 3] = (t.translationX * ppm).toFloat()
            out[i * 3 + 1] = (t.translationY * ppm).toFloat()
            out[i * 3 + 2] = s.angleDeg.toFloat()
        }
        return out
    }

    private fun unwrap(previous: Double, raw: Double): Double {
        var d = raw - previous
        d -= 360.0 * floor((d + 180.0) / 360.0)
        return previous + d
    }

    private fun advance() {
        val ms = t0 + step * dt * 1000.0
        sync(ms)
        impacts.clear()
        world.step(1, dt)
        for ((a, b) in impacts) stopAtImpact(a, b)
        step++
        val after = t0 + step * dt * 1000.0
        for (c in colliderStates) if (c.inWorld && c.spec.moving) {
            place(c.body, c.spec.poseAt(after.coerceAtMost(c.spec.endMs)))
            c.body.setLinearVelocity(0.0, 0.0)
            c.body.angularVelocity = 0.0
        }
        for (s in states) if (!s.dynamic && s.inWorld && after <= s.spec.endMs) {
            val pose = s.spec.poseAt(after)
            place(s.body, pose)
            s.angleDeg = pose.angle
        }
        snapshots.add(capture())
    }

    @Synchronized
    fun sample(id: Long, timeMs: Double): PhysicsPose? {
        val i = index[id] ?: return null
        val spec = states[i].spec
        if (spec.static || timeMs <= spec.physicsStartMs || timeMs < spec.startMs || timeMs > spec.endMs) return null
        val f = ((timeMs - t0) / (dt * 1000.0)).coerceAtLeast(0.0)
        val k0 = floor(f).toInt().coerceAtMost(MaxSteps)
        val k1 = (k0 + 1).coerceAtMost(MaxSteps)
        while (snapshots.size <= k1 && snapshots.size <= MaxSteps) advance()
        val a = snapshots[k0.coerceAtMost(snapshots.lastIndex)]
        val b = snapshots[k1.coerceAtMost(snapshots.lastIndex)]
        val u = if (k0 >= MaxSteps) 0.0 else (f - k0).coerceIn(0.0, 1.0)
        fun mix(c: Int): Double? {
            val x = a[i * 3 + c].toDouble()
            val y = b[i * 3 + c].toDouble()
            return when {
                x.isNaN() && y.isNaN() -> null
                x.isNaN() -> y
                y.isNaN() -> x
                else -> x + (y - x) * u
            }
        }
        return PhysicsPose(mix(0) ?: return null, mix(1) ?: return null, mix(2) ?: return null)
    }

    companion object {
        const val MaxSteps = 120 * 600
    }
}
