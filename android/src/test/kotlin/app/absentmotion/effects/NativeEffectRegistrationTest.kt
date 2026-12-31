package app.absentmotion.effects

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class NativeEffectRegistrationTest {
    private val pack = File("../shared/assets/effects")

    @Test fun everyNativeEffectIsKnownToTheEngine() {
        val engine = File("../shared/cpp").walkTopDown().filter { it.isFile && it.extension in setOf("cpp", "h") }.joinToString("\n") { it.readText() }
        val index = JSONArray(File(pack, "index.json").readText()).let { a -> List(a.length()) { a.getString(it) } }
        val missing = index.filter { key ->
            val definition = JSONObject(File(pack, "$key.json").readText())
            definition.optBoolean("native") && "\"absent.$key\"" !in engine && "\"$key\"" !in engine
        }
        assertEquals("native effects the engine would reject when loading them", emptyList<String>(), missing)
    }

    @Test fun objectPhysicsLoadsAsAMotionEffect() {
        val motion = File("../shared/cpp/motion.cpp").readText()
        val ids = Regex("""kMotionIds\[\]\s*=\s*\{([^}]*)\}""").find(motion)!!.groupValues[1]
        assertEquals(true, "\"absent.objectphysics\"" in ids)
    }
}
