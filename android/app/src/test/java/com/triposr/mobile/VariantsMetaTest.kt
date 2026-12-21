package com.triposr.mobile

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A project's meta.json with several results, and the meta older builds wrote (org.json needs Robolectric). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VariantsMetaTest {
    /** Exactly what writeMeta wrote before variants existed. */
    private val oldMeta = """{"name":"מודל 3","created":1766000000000,"backend":"NPU","quality":"Hunyuan3D-2mini Turbo · 5 צעדים",
        "seconds":22.3,"vertices":285000,"triangles":571000,"timings":{"SEGMENT":0.8,"DENOISE":4.2},"kind":"HUNYUAN_TURBO",
        "params":"","favorite":true}"""

    @Test fun oldMetaLoadsAsOneResult() {
        val p = Variants.fromJson("1766", JSONObject(oldMeta))
        assertEquals("מודל 3", p.name)
        assertEquals(571000, p.triangles)
        assertEquals(4.2, p.timings["DENOISE"]!!, 1e-9)
        assertTrue(p.favorite)
        assertTrue(p.variants.isEmpty())
        assertEquals(1, p.variantCount)
        val v = p.allVariants.single()
        assertEquals(Variants.MAIN_FILE, v.file)
        assertEquals("HUNYUAN_TURBO", v.kind)
        assertEquals("render.png", v.renderFile)
        assertEquals(22.3, v.seconds, 1e-9)
    }

    @Test fun singleResultIsWrittenInTheOldFormat() {
        val p = Variants.fromJson("1766", JSONObject(oldMeta))
        val j = Variants.toJson(p)
        assertFalse(j.has("variants"))
        // The same keys and values as before.
        val old = JSONObject(oldMeta)
        for (k in old.keys()) assertEquals(k, old.get(k).toString(), j.get(k).toString())
    }

    private fun threeResults(): Project {
        val base = Project("42", "ספל", 1766000000000, "NPU", "SF3D", 20.0, 34000, 68000, mapOf("ENCODE" to 3.0), "SF3D")
        return base.withVariants(listOf(
            Variant(Variants.MAIN_FILE, "SF3D", 0, 19.6, 68000, 34000, "Stable Fast 3D", "NPU", mapOf("ENCODE" to 3.0)),
            Variant("variant_2.bin", "HUNYUAN_TURBO", 0, 22.3, 571000, 285000, "Turbo · 5", "NPU", mapOf("DENOISE" to 4.2)),
            Variant("variant_3.bin", "HUNYUAN_TURBO", 731_552, 21.0, 463000, 231000, "Turbo · 5 · וריאציה 731552", "NPU"),
        ))
    }

    @Test fun severalResultsRoundTrip() {
        val p = threeResults()
        val back = Variants.fromJson("42", JSONObject(Variants.toJson(p).toString()))
        assertEquals(p, back)
        assertEquals(3, back.variantCount)
        assertEquals(731_552L, back.allVariants[2].seed)
        assertEquals("variant_3.png", back.allVariants[2].renderFile)
        // The project's own fields describe the main result, so older builds and the cards read it.
        assertEquals("SF3D", back.kind)
        assertEquals(68000, back.triangles)
        assertEquals("sr", back.group)
    }

    @Test fun newMetaStillHasTheOldFields() {
        val j = Variants.toJson(threeResults())
        for (k in listOf("name", "created", "backend", "quality", "seconds", "vertices", "triangles", "timings", "kind", "params", "favorite"))
            assertTrue(k, j.has(k))
        assertEquals(3, j.getJSONArray("variants").length())
    }

    @Test fun badVariantListFallsBackToOneResult() {
        val j = JSONObject(oldMeta).put("variants", org.json.JSONArray()
            .put(JSONObject().put("file", "variant_2.bin").put("kind", "SF3D"))
            .put(JSONObject().put("file", "variant_3.bin").put("kind", "SF3D")))
        assertEquals(1, Variants.fromJson("x", j).variantCount)
        val oneEntry = JSONObject(oldMeta).put("variants", org.json.JSONArray().put(JSONObject().put("file", "mesh.bin").put("kind", "SF3D")))
        assertEquals(1, Variants.fromJson("x", oneEntry).variantCount)
    }

    @Test fun makeMainSwapsFilesAndFields() {
        val p = threeResults()
        val (list, swaps) = Variants.makeMain(p.allVariants, 2)
        assertEquals(listOf(Variants.MAIN_FILE to "variant_3.bin", "render.png" to "variant_3.png"), swaps)
        assertEquals(Variants.MAIN_FILE, list[0].file)
        assertEquals(731_552L, list[0].seed)
        assertEquals("SF3D", list[2].kind)
        assertEquals("variant_3.bin", list[2].file)
        assertEquals("variant_2.bin", list[1].file)
        val n = p.withVariants(list)
        assertEquals("HUNYUAN_TURBO", n.kind)
        assertEquals(463000, n.triangles)
        assertEquals("sg", n.group)
        // Keeping only the chosen one: back to the old single format.
        val single = p.withVariants(list.take(1))
        assertTrue(single.variants.isEmpty())
        assertFalse(Variants.toJson(single).has("variants"))
        assertEquals(463000, single.allVariants.single().triangles)
        // The main one, or an index out of range, changes nothing.
        assertEquals(p.allVariants to emptyList<Pair<String, String>>(), Variants.makeMain(p.allVariants, 0))
        assertEquals(p.allVariants to emptyList<Pair<String, String>>(), Variants.makeMain(p.allVariants, 9))
    }

    @Test fun newFileNamesDontClash() {
        val list = threeResults().allVariants
        assertEquals("variant_4.bin", Variants.newFile(list))
        assertEquals("variant_2.bin", Variants.newFile(list.take(1)))
        assertEquals("variant_2.bin", Variants.newFile(listOf(list[0], list[2])))
    }
}
