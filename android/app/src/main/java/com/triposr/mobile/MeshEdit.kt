package com.triposr.mobile

/**
 * Touch-up of a finished mesh: rub parts away, flatten bumps and spikes, drop loose pieces.
 * Works on a copy; [result] gives the cleaned mesh. Each stroke can be undone.
 */
/**
 * Strokes are closed on a background thread while the finger can already start the next one, so
 * everything that reads or changes the model is synchronized on the editor.
 */
class MeshEditor(private val src: Mesh) {
    companion object {
        /** How much memory the undo history may keep. */
        const val MAX_UNDO_BYTES = 24L shl 20
    }
    // Everything grows: closing a hole adds a vertex and triangles.
    /** Vertex positions as edited so far. */
    var positions: FloatArray = src.positions.copyOf(); private set
    var colors: FloatArray = src.colors.copyOf(); private set
    private var idx = src.indices.copyOf()
    private var uv = src.uvs?.copyOf()
    private var nv = src.vertexCount
    private var nt = src.triangleCount
    private var alive = BooleanArray(nt) { true }
    /** How many live triangles use each vertex; 0 = the vertex is gone. */
    private var degree = IntArray(nv).also { d -> for (v in idx) d[v]++ }
    /** The triangles still there. A new array after every change. */
    @Volatile var indices: IntArray = src.indices; private set

    private class Step(val killed: IntArray, val added: IntArray, val moved: IntArray, val old: FloatArray, val new: FloatArray) {
        val bytes get() = 4L * (killed.size + added.size + moved.size + old.size + new.size)
    }
    private val steps = ArrayList<Step>()
    private val undone = ArrayList<Step>()
    /** Normals as they were when the stroke began: pushing along them does not feed on itself. */
    private var strokeNormals: FloatArray? = null
    private var killed = IntList()
    private var moved = IntList()
    private var old = FloatList()
    private var touched = BooleanArray(nv)
    private var flag = BooleanArray(nv)

    val changed get() = steps.isNotEmpty()
    val canUndo get() = steps.isNotEmpty()
    val canRedo get() = undone.isNotEmpty()

    /** What a brush touches: the vertices, how strongly each (1 in the middle, 0 at the edge), and the brush's radius in model units. */
    class Pick(val verts: IntArray, val weight: FloatArray, val radius: Float)

    // Neighbours of each vertex (built when first needed): nList[nStart[v] until nStart[v + 1]].
    private var nStart = IntArray(0)
    private var nList = IntArray(0)

    // Triangles around each vertex: tList[tStart[v] until tStart[v + 1]] (built with the neighbours).
    private var tStart = IntArray(0)
    private var tList = IntArray(0)

    private fun neighbours() {
        if (nStart.isNotEmpty()) return
        val start = IntArray(nv + 1); val ts = IntArray(nv + 1)
        for (t in 0 until nt) if (alive[t]) for (e in 0..2) { start[idx[t * 3 + e] + 1] += 2; ts[idx[t * 3 + e] + 1]++ }
        for (v in 0 until nv) { start[v + 1] += start[v]; ts[v + 1] += ts[v] }
        val fill = start.copyOf(nv); val tf = ts.copyOf(nv)
        val list = IntArray(start[nv]); val tl = IntArray(ts[nv])
        for (t in 0 until nt) if (alive[t]) for (e in 0..2) {
            val v = idx[t * 3 + e]
            list[fill[v]++] = idx[t * 3 + (e + 1) % 3]
            list[fill[v]++] = idx[t * 3 + (e + 2) % 3]
            tl[tf[v]++] = t
        }
        nStart = start; nList = list; tStart = ts; tList = tl
    }

    /** Normals kept up to date while shaping, so the light shows a dent as a dent while the finger moves. */
    private var live: FloatArray? = null

    /** The current normals (shared, do not change). */
    @Synchronized fun liveNormals(): FloatArray {
        val n = live
        if (n != null && n.size >= nv * 3) return n
        return MeshTools.normals(positions.copyOf(nv * 3), indices).also { live = it }
    }

    /** Recomputes the normals of [verts] and the vertices around them. */
    private fun updateNormals(verts: IntArray) {
        if (verts.isEmpty()) return
        val n = liveNormals()
        neighbours()
        val ring = IntList()
        fun mark(v: Int) { if (!flag[v]) { flag[v] = true; ring.add(v) } }
        for (v in verts) { mark(v); for (k in nStart[v] until nStart[v + 1]) mark(nList[k]) }
        val all = ring.toArray()
        for (v in all) {
            flag[v] = false
            var x = 0f; var y = 0f; var z = 0f
            for (k in tStart[v] until tStart[v + 1]) {
                val t = tList[k]
                val a = idx[t * 3] * 3; val b = idx[t * 3 + 1] * 3; val c = idx[t * 3 + 2] * 3
                val ux = positions[b] - positions[a]; val uy = positions[b + 1] - positions[a + 1]; val uz = positions[b + 2] - positions[a + 2]
                val wx = positions[c] - positions[a]; val wy = positions[c + 1] - positions[a + 1]; val wz = positions[c + 2] - positions[a + 2]
                x += uy * wz - uz * wy; y += uz * wx - ux * wz; z += ux * wy - uy * wx
            }
            val l = kotlin.math.sqrt(x * x + y * y + z * z)
            if (l > 1e-12f) { n[v * 3] = x / l; n[v * 3 + 1] = y / l; n[v * 3 + 2] = z / l }
        }
    }

    private fun room(verts: Int, tris: Int) {
        if (nv + verts > degree.size) {
            val n = (nv + verts) * 5 / 4 + 16
            positions = positions.copyOf(n * 3); colors = colors.copyOf(n * 3)
            degree = degree.copyOf(n); touched = touched.copyOf(n); flag = flag.copyOf(n)
        }
        if (nt + tris > alive.size) {
            val n = (nt + tris) * 5 / 4 + 16
            idx = idx.copyOf(n * 3); alive = alive.copyOf(n); uv = uv?.copyOf(n * 6)
        }
    }

    /** True when a live triangle has the edge [b] -> [a], the other side of [a] -> [b]. Needs [neighbours]. */
    private fun hasTwin(a: Int, b: Int): Boolean {
        for (k in tStart[b] until tStart[b + 1]) {
            val t = tList[k]
            if (!alive[t]) continue
            for (e in 0..2) if (idx[t * 3 + e] == b && idx[t * 3 + (e + 1) % 3] == a) return true
        }
        return false
    }

    /**
     * Closes the holes left by the triangles in [gone]. Returns the triangles added.
     * Only primitive arrays: a set of boxed edge keys here ran a 337K-triangle model out of
     * memory (neighbouring vertex numbers made the keys collide, and the set turned into trees).
     */
    private fun close(gone: IntArray): IntArray {
        // The gone triangles around each of their corners (corners numbered by [slots]).
        val corners = IntArray(gone.size * 3) { idx[gone[it / 3] * 3 + it % 3] }
        val verts = slots(corners, IntArray(0))
        val start = IntArray(verts.size + 1)
        for (c in corners) start[slot[c] + 1]++
        for (i in verts.indices) start[i + 1] += start[i]
        val fill = start.copyOf(verts.size); val around = IntArray(corners.size)
        for ((i, c) in corners.withIndex()) around[fill[slot[c]]++] = gone[i / 3]
        /** True when another gone triangle has the edge b -> a: then a -> b is inside the cut, not on its rim. */
        fun cutTwin(a: Int, b: Int): Boolean {
            val l = slot[b]
            for (k in start[l] until start[l + 1]) {
                val t = around[k]
                for (e in 0..2) if (idx[t * 3 + e] == b && idx[t * 3 + (e + 1) % 3] == a) return true
            }
            return false
        }
        // A rim edge: the triangle on its other side is still there.
        val ra = IntList(); val rb = IntList(); val rt = IntList(); val rca = IntList(); val rcb = IntList()
        for (t in gone) for (e in 0..2) {
            val a = idx[t * 3 + e]; val b = idx[t * 3 + (e + 1) % 3]
            if (degree[a] == 0 || degree[b] == 0 || cutTwin(a, b)) continue
            ra.add(a); rb.add(b); rt.add(t); rca.add(e); rcb.add((e + 1) % 3)
        }
        unslot(verts)
        if (ra.size == 0) return IntArray(0)
        return patch(ra.toArray(), rb.toArray(), rt.toArray(), rca.toArray(), rcb.toArray())
    }

    /** Vertex -> its place in the list [patch] or [holesIn] is working on; -1 when it has none. */
    private var slot = IntArray(0)

    /** Numbers the vertices of [a] and [b] 0, 1, 2 … in [slot]; returns the vertices in that order. Undo with [unslot]. */
    private fun slots(a: IntArray, b: IntArray): IntArray {
        if (slot.size < nv) slot = IntArray(degree.size).also { it.fill(-1) }
        val list = IntList(a.size)
        for (v in a) if (slot[v] < 0) { slot[v] = list.size; list.add(v) }
        for (v in b) if (slot[v] < 0) { slot[v] = list.size; list.add(v) }
        return list.toArray()
    }

    private fun unslot(verts: IntArray) { for (v in verts) slot[v] = -1 }

    /**
     * Skins over holes, as if the object was solid and cut with a knife. The rim is given as
     * edges [ra] -> [rb] (the way the patch runs along them); [rt], [rca] and [rcb] say which
     * triangle and corners each edge takes its texture place from. Each hole's rim is joined to
     * its middle through rings of new vertices, about as far apart as the rim's own, and the
     * skin is relaxed taut like a soap film. Returns the triangles added.
     */
    private fun patch(ra: IntArray, rb: IntArray, rt: IntArray, rca: IntArray, rcb: IntArray): IntArray {
        val verts = slots(ra, rb)
        val m = verts.size
        val la = IntArray(ra.size) { slot[ra[it]] }; val lb = IntArray(rb.size) { slot[rb[it]] }
        unslot(verts)
        val parent = IntArray(m) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in la.indices) { val x = find(la[i]); val y = find(lb[i]); if (x != y) parent[y] = x }

        val next = IntArray(m) { -1 }; val prev = IntArray(m) { -1 }
        // The rims: one per loop, listing its edges' start vertices in order (a vertex can be there twice).
        val rimOf = IntArray(m) { -1 }
        var rims = 0
        val rimOfEdge = IntArray(la.size)
        for (i in la.indices) {
            next[la[i]] = lb[i]; prev[lb[i]] = la[i]
            val root = find(la[i])
            if (rimOf[root] < 0) rimOf[root] = rims++
            rimOfEdge[i] = rimOf[root]
        }
        val count = IntArray(rims); val first = IntArray(rims + 1)
        for (r in rimOfEdge) count[r]++
        for (r in 0 until rims) first[r + 1] = first[r] + count[r]
        val members = IntArray(la.size)   // local vertex of each rim edge, grouped by rim
        val fill = first.copyOf(rims)
        val sum = FloatArray(rims * 6)
        for (i in la.indices) {
            val r = rimOfEdge[i]; members[fill[r]++] = la[i]
            val a = verts[la[i]]
            for (c in 0..2) { sum[r * 6 + c] += positions[a * 3 + c]; sum[r * 6 + 3 + c] += colors[a * 3 + c] }
        }
        val rings = IntArray(rims) { 1 }; val middle = IntArray(rims) { -1 }
        var moreV = 0; var moreT = 0
        for (r in 0 until rims) {
            val n = count[r]
            if (n < 3) continue
            rings[r] = (n / 6).coerceIn(1, 16)
            moreV += n * (rings[r] - 1) + 1; moreT += n * (2 * rings[r] - 1)
        }
        room(moreV, moreT)
        // chain[a]: the first of a's ring vertices (ring 1 .. rings - 1); ring 0 is a itself.
        val chain = IntArray(m) { -1 }
        for (r in 0 until rims) {
            val n = count[r]
            if (n < 3) continue
            val k = rings[r]
            for (j in first[r] until first[r + 1]) {
                val a = verts[members[j]]
                chain[members[j]] = nv
                for (ring in 1 until k) {
                    val f = ring.toFloat() / k
                    for (c in 0..2) {
                        positions[nv * 3 + c] = positions[a * 3 + c] + f * (sum[r * 6 + c] / n - positions[a * 3 + c])
                        colors[nv * 3 + c] = colors[a * 3 + c] + f * (sum[r * 6 + 3 + c] / n - colors[a * 3 + c])
                    }
                    degree[nv] = 0; nv++
                }
            }
            middle[r] = nv
            for (c in 0..2) { positions[nv * 3 + c] = sum[r * 6 + c] / n; colors[nv * 3 + c] = sum[r * 6 + 3 + c] / n }
            degree[nv] = 0; nv++
        }
        val added = IntList(moreT)
        fun tri(a: Int, b: Int, c: Int, i: Int) {
            idx[nt * 3] = a; idx[nt * 3 + 1] = b; idx[nt * 3 + 2] = c
            uv?.let { u ->
                // The rim's own place in the texture, so the patch takes the color around it.
                val from = rt[i]
                u[nt * 6] = u[from * 6 + rca[i] * 2]; u[nt * 6 + 1] = u[from * 6 + rca[i] * 2 + 1]
                u[nt * 6 + 2] = u[from * 6 + rcb[i] * 2]; u[nt * 6 + 3] = u[from * 6 + rcb[i] * 2 + 1]
                u[nt * 6 + 4] = u[nt * 6]; u[nt * 6 + 5] = u[nt * 6 + 1]
            }
            alive[nt] = true
            degree[a]++; degree[b]++; degree[c]++
            added.add(nt); nt++
        }
        for (i in la.indices) {
            val r = rimOfEdge[i]
            if (middle[r] < 0) continue
            val ca = chain[la[i]]; val cb = chain[lb[i]]
            if (ca < 0 || cb < 0) continue
            val a = ra[i]; val b = rb[i]
            fun at(v: Int, c: Int, ring: Int) = if (ring == 0) v else c + ring - 1
            for (ring in 0 until rings[r] - 1) {
                tri(at(a, ca, ring), at(b, cb, ring), at(b, cb, ring + 1), i)
                tri(at(a, ca, ring), at(b, cb, ring + 1), at(a, ca, ring + 1), i)
            }
            tri(at(a, ca, rings[r] - 1), at(b, cb, rings[r] - 1), middle[r], i)
        }
        // Relax the skin (the rim stays): every new vertex moves to the middle of its four neighbours.
        for (r in 0 until rims) {
            if (middle[r] < 0 || rings[r] < 2) continue
            val k = rings[r]; val n = count[r]
            val tmp = FloatArray(n * (k - 1) * 3)
            repeat(k * 6) {
                var mx = 0f; var my = 0f; var mz = 0f
                for (j in 0 until n) {
                    val la0 = members[first[r] + j]
                    val a = verts[la0]
                    val ca = chain[la0]
                    val cn = chain[if (next[la0] >= 0) next[la0] else la0].let { if (it < 0) ca else it }
                    val cp = chain[if (prev[la0] >= 0) prev[la0] else la0].let { if (it < 0) ca else it }
                    for (ring in 1 until k) {
                        val inner = if (ring == k - 1) middle[r] else ca + ring
                        val outer = if (ring == 1) a else ca + ring - 2
                        val o = (j * (k - 1) + ring - 1) * 3
                        for (c in 0..2) tmp[o + c] = (positions[inner * 3 + c] + positions[outer * 3 + c] +
                            positions[(cn + ring - 1) * 3 + c] + positions[(cp + ring - 1) * 3 + c]) / 4f
                    }
                    val last = (ca + k - 2) * 3
                    mx += positions[last]; my += positions[last + 1]; mz += positions[last + 2]
                }
                for (j in 0 until n) {
                    val ca = chain[members[first[r] + j]]
                    for (ring in 1 until k) System.arraycopy(tmp, (j * (k - 1) + ring - 1) * 3, positions, (ca + ring - 1) * 3, 3)
                }
                positions[middle[r] * 3] = mx / n; positions[middle[r] * 3 + 1] = my / n; positions[middle[r] * 3 + 2] = mz / n
            }
        }
        nStart = IntArray(0); live = null  // the neighbours and normals changed
        return added.toArray()
    }

    /**
     * Vertices under a round brush at ([x], [y]) with radius [r], all in view pixels, for the
     * camera [mvp]. Unless [through], only the surface facing the camera: what lies behind stays.
     */
    @Synchronized fun pick(mvp: FloatArray, w: Int, h: Int, x: Float, y: Float, r: Float, through: Boolean): Pick {
        val hit = IntList(); val depth = FloatList(); val dist = FloatList()
        var near = Float.MAX_VALUE
        val r2 = r * r
        val nrm = if (through) null else liveNormals()
        for (v in 0 until nv) {
            if (degree[v] == 0) continue
            val px = positions[v * 3]; val py = positions[v * 3 + 1]; val pz = positions[v * 3 + 2]
            val cw = mvp[3] * px + mvp[7] * py + mvp[11] * pz + mvp[15]
            if (cw <= 0f) continue
            // A surface turned away from the camera (the back of a thin part) is left alone.
            if (nrm != null && mvp[3] * nrm[v * 3] + mvp[7] * nrm[v * 3 + 1] + mvp[11] * nrm[v * 3 + 2] > 0.1f) continue
            val sx = ((mvp[0] * px + mvp[4] * py + mvp[8] * pz + mvp[12]) / cw * 0.5f + 0.5f) * w
            val sy = (0.5f - (mvp[1] * px + mvp[5] * py + mvp[9] * pz + mvp[13]) / cw * 0.5f) * h
            val dx = sx - x; val dy = sy - y
            val d2 = dx * dx + dy * dy
            if (d2 > r2) continue
            hit.add(v); depth.add(cw); dist.add(d2 / r2)
            if (cw < near) near = cw
        }
        val all = hit.toArray(); val d = depth.toArray(); val q = dist.toArray()
        if (all.isEmpty()) return Pick(all, q, 0f)
        // The brush's radius where the nearest hit is (the view angle is 40 degrees), and one brush width deep.
        val radius = r * 0.728f * near / h
        val reach = maxOf(radius * 1.2f, 0.01f)
        val out = IntList(); val wt = FloatList()
        for (i in all.indices) if (through || d[i] <= near + reach) {
            out.add(all[i])
            val k = 1f - q[i]          // 1 in the middle, 0 at the edge, soft in between
            wt.add(k * k * (3f - 2f * k))
        }
        return Pick(out.toArray(), wt.toArray(), radius)
    }

    /** Removes every triangle that touches one of [verts]. */
    @Synchronized fun erase(verts: IntArray) {
        if (verts.isEmpty()) return
        for (v in verts) flag[v] = true
        var any = false
        for (t in 0 until nt) {
            if (!alive[t]) continue
            val a = idx[t * 3]; val b = idx[t * 3 + 1]; val c = idx[t * 3 + 2]
            if (flag[a] || flag[b] || flag[c]) { kill(t); any = true }
        }
        for (v in verts) flag[v] = false
        if (any) rebuild()
    }

    private fun kill(t: Int) {
        alive[t] = false; killed.add(t)
        for (e in 0..2) degree[idx[t * 3 + e]]--
    }

    /** Notes where [verts] were before the stroke moves them, for undo. */
    private fun remember(verts: IntArray) {
        for (v in verts) if (!touched[v]) {
            touched[v] = true; moved.add(v)
            old.add(positions[v * 3]); old.add(positions[v * 3 + 1]); old.add(positions[v * 3 + 2])
        }
    }

    private fun normalsNow(): FloatArray = strokeNormals ?: liveNormals().copyOf().also { strokeNormals = it }

    /** Pulls the picked vertices toward the middle of their neighbours: bumps and spikes sink into the surface. */
    @Synchronized fun smooth(p: Pick, strength: Float = 1f) {
        val verts = p.verts
        if (verts.isEmpty()) return
        neighbours()
        remember(verts)
        val next = FloatArray(verts.size * 3)
        repeat(3) {
            for ((i, v) in verts.withIndex()) {
                var sx = 0f; var sy = 0f; var sz = 0f
                val from = nStart[v]; val to = nStart[v + 1]
                for (k in from until to) { val n = nList[k]; sx += positions[n * 3]; sy += positions[n * 3 + 1]; sz += positions[n * 3 + 2] }
                val c = (to - from).toFloat()
                val f = if (c == 0f) 0f else 0.7f * strength.coerceIn(0f, 1f) * p.weight[i]
                next[i * 3] = positions[v * 3] + f * (sx / maxOf(c, 1f) - positions[v * 3])
                next[i * 3 + 1] = positions[v * 3 + 1] + f * (sy / maxOf(c, 1f) - positions[v * 3 + 1])
                next[i * 3 + 2] = positions[v * 3 + 2] + f * (sz / maxOf(c, 1f) - positions[v * 3 + 2])
            }
            for ((i, v) in verts.withIndex()) { positions[v * 3] = next[i * 3]; positions[v * 3 + 1] = next[i * 3 + 1]; positions[v * 3 + 2] = next[i * 3 + 2] }
        }
        updateNormals(verts)
    }

    /** The average direction the picked surface faces (stroke-start normals), or null when it has none. */
    private fun facing(p: Pick): FloatArray? {
        val n = normalsNow()
        var nx = 0f; var ny = 0f; var nz = 0f
        for ((i, v) in p.verts.withIndex()) {
            if (v * 3 + 2 >= n.size) continue
            val w = p.weight[i]
            nx += n[v * 3] * w; ny += n[v * 3 + 1] * w; nz += n[v * 3 + 2] * w
        }
        val l = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        return if (l < 1e-6f) null else floatArrayOf(nx / l, ny / l, nz / l)
    }

    /**
     * Pushes the picked surface outward ([amount] > 0, adds material) or inward ([amount] < 0),
     * in brush radii. The whole patch moves one way, the way it faces on average: each vertex
     * going along its own normal squeezed a bump thinner and taller instead of lowering it.
     */
    @Synchronized fun push(p: Pick, amount: Float) {
        if (p.verts.isEmpty()) return
        val d = facing(p) ?: return
        remember(p.verts)
        for ((i, v) in p.verts.withIndex()) {
            val k = amount * p.radius * p.weight[i]
            positions[v * 3] += d[0] * k; positions[v * 3 + 1] += d[1] * k; positions[v * 3 + 2] += d[2] * k
        }
        updateNormals(p.verts)
    }

    /** The plane a flatten stroke presses toward: a point and a direction, set where the stroke begins. */
    private var plane: FloatArray? = null

    /**
     * Presses the picked surface onto one flat plane. The plane is fixed where the stroke begins
     * (the surface under the first touch) and stays put while the finger moves, like a ruler held
     * against the model: what sticks out is pushed in and what is sunk is filled, up to that level.
     */
    @Synchronized fun flatten(p: Pick, strength: Float = 1f) {
        if (p.verts.size < 3) return
        val pl = plane ?: run {
            val d = facing(p) ?: return
            var cx = 0f; var cy = 0f; var cz = 0f; var sum = 0f
            for ((i, v) in p.verts.withIndex()) {
                val w = p.weight[i]
                cx += positions[v * 3] * w; cy += positions[v * 3 + 1] * w; cz += positions[v * 3 + 2] * w; sum += w
            }
            if (sum == 0f) return
            floatArrayOf(cx / sum, cy / sum, cz / sum, d[0], d[1], d[2]).also { plane = it }
        }
        remember(p.verts)
        for ((i, v) in p.verts.withIndex()) {
            val off = (positions[v * 3] - pl[0]) * pl[3] + (positions[v * 3 + 1] - pl[1]) * pl[4] + (positions[v * 3 + 2] - pl[2]) * pl[5]
            val f = off * strength.coerceIn(0f, 1f) * kotlin.math.sqrt(p.weight[i])
            positions[v * 3] -= pl[3] * f; positions[v * 3 + 1] -= pl[4] * f; positions[v * 3 + 2] -= pl[5] * f
        }
        updateNormals(p.verts)
    }

    // What a pull stroke holds on to, from where it began.
    private var held: Pick? = null

    /** Takes hold of the picked part, to be moved with [drag]. */
    @Synchronized fun grab(p: Pick) { held = p; remember(p.verts) }

    /** Moves the held part by ([dx], [dy], [dz]): fully in the middle of the brush, less toward its edge. */
    @Synchronized fun drag(dx: Float, dy: Float, dz: Float) {
        val p = held ?: return
        for ((i, v) in p.verts.withIndex()) {
            val w = p.weight[i]
            positions[v * 3] += dx * w; positions[v * 3 + 1] += dy * w; positions[v * 3 + 2] += dz * w
        }
        updateNormals(p.verts)
    }

    /** Stretches or squeezes the whole model about its middle, as one step. */
    @Synchronized fun scale(sx: Float, sy: Float, sz: Float) {
        endStroke()
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        val used = IntList()
        for (v in 0 until nv) if (degree[v] > 0) {
            used.add(v)
            for (c in 0..2) { lo[c] = minOf(lo[c], positions[v * 3 + c]); hi[c] = maxOf(hi[c], positions[v * 3 + c]) }
        }
        val all = used.toArray()
        if (all.isEmpty()) return
        remember(all)
        val k = floatArrayOf(sx, sy, sz)
        for (v in all) for (c in 0..2) {
            val mid = (lo[c] + hi[c]) / 2
            positions[v * 3 + c] = mid + (positions[v * 3 + c] - mid) * k[c]
        }
        this.live = null
        endStroke()
    }

    /**
     * Automatic repair, as one step: loose pieces go, and spikes (vertices standing far out from
     * their neighbours, the needles a reconstruction leaves) are pulled back into the surface.
     * Returns how many pieces went and how many spike vertices were settled.
     */
    @Synchronized fun autoFix(): Triple<Int, Int, Int> {
        val pieces = removeLooseQuiet()
        val holes = closeOpen()
        neighbours()
        // Settling a spike moves it toward its neighbours; on a sheet one cell thin, the corners on
        // its two faces share those neighbours and could land on one point. The print check joins
        // corners at one point, so the model then counted as no longer closed: such corners go back.
        val before = positions.copyOf(nv * 3)
        val moved = BooleanArray(nv)
        val pinned = pinchedVertices()
        var settled = 0
        for (round in 0 until 4) {
            val spikes = IntList()
            for (v in 0 until nv) {
                if (degree[v] == 0 || pinned[v]) continue
                val from = nStart[v]; val to = nStart[v + 1]
                if (to == from) continue
                var sx = 0f; var sy = 0f; var sz = 0f; var edge = 0f
                for (k in from until to) {
                    val n = nList[k]
                    val ex = positions[n * 3] - positions[v * 3]; val ey = positions[n * 3 + 1] - positions[v * 3 + 1]; val ez = positions[n * 3 + 2] - positions[v * 3 + 2]
                    sx += ex; sy += ey; sz += ez
                    edge += kotlin.math.sqrt(ex * ex + ey * ey + ez * ez)
                }
                val c = (to - from).toFloat()
                val off = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz) / c   // how far from the neighbours' middle
                if (off > 0.45f * edge / c) spikes.add(v)
            }
            val sp = spikes.toArray()
            if (sp.isEmpty()) break
            if (round == 0) settled = sp.size
            for (v in sp) moved[v] = true
            smooth(Pick(sp, FloatArray(sp.size) { 1f }, 0f), 1f)
        }
        keepApart(moved, before)
        endStroke()
        return Triple(pieces, holes, settled)
    }

    /**
     * Vertices where the surface is pinched: their triangles do not make one fan joined edge to
     * edge (two parts of a voxel model touching at a corner or along an edge). The print check takes
     * such a corner apart into one copy per fan; moving it, or a neighbour, can make those copies
     * meet again, and the model no longer counts as closed. Those and their neighbours stay put.
     */
    private fun pinchedVertices(): BooleanArray {
        neighbours()
        val pinched = BooleanArray(nv)
        var parent = IntArray(16)
        for (v in 0 until nv) {
            if (degree[v] == 0) continue
            val ts = tStart[v]; val te = tStart[v + 1]; val m = te - ts
            if (m > parent.size) parent = IntArray(m * 2)
            for (i in 0 until m) parent[i] = i
            fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
            val from = nStart[v]; val to = nStart[v + 1]
            for (k in from until to) {
                val w = nList[k]
                var c = 0
                for (k2 in from until to) if (nList[k2] == w) c++
                if (c != 2) { pinched[v] = true; continue }
                // The two triangles around v that hold the edge v-w are one fan.
                var a = -1
                for (i in 0 until m) {
                    val t = tList[ts + i]
                    if (idx[t * 3] == w || idx[t * 3 + 1] == w || idx[t * 3 + 2] == w) {
                        if (a < 0) a = i else { parent[find(i)] = find(a); break }
                    }
                }
            }
            if (pinched[v]) continue
            val r = find(0)
            for (i in 1 until m) if (find(i) != r) { pinched[v] = true; break }
        }
        val out = pinched.copyOf()
        for (v in 0 until nv) if (pinched[v]) for (k in nStart[v] until nStart[v + 1]) out[nList[k]] = true
        return out
    }

    /**
     * Puts back each [moved] vertex that ended (nearly) on another vertex two steps away or less,
     * to where it was in [before]. "Nearly": closer than a hundred-thousandth of the model's size.
     */
    private fun keepApart(moved: BooleanArray, before: FloatArray) {
        neighbours()
        val lo = FloatArray(3) { Float.MAX_VALUE }; val hi = FloatArray(3) { -Float.MAX_VALUE }
        for (v in 0 until nv) if (degree[v] > 0) for (c in 0..2) {
            lo[c] = minOf(lo[c], positions[v * 3 + c]); hi[c] = maxOf(hi[c], positions[v * 3 + c])
        }
        val size = maxOf(hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2])
        val eps2 = (size * 1e-5f) * (size * 1e-5f)
        fun close2(a: Int, b: Int): Boolean {
            val dx = positions[a * 3] - positions[b * 3]; val dy = positions[a * 3 + 1] - positions[b * 3 + 1]; val dz = positions[a * 3 + 2] - positions[b * 3 + 2]
            return dx * dx + dy * dy + dz * dz < eps2
        }
        val back = IntList()
        repeat(3) {
            back.clear()
            for (v in 0 until nv) if (moved[v]) {
                var hit = false
                loop@ for (k in nStart[v] until nStart[v + 1]) {
                    val n = nList[k]
                    if (close2(v, n)) { hit = true; break }
                    for (k2 in nStart[n] until nStart[n + 1]) { val w = nList[k2]; if (w != v && close2(v, w)) { hit = true; break@loop } }
                }
                if (hit) back.add(v)
            }
            if (back.size == 0) return
            val list = back.toArray()
            for (v in list) { System.arraycopy(before, v * 3, positions, v * 3, 3); moved[v] = false }
            updateNormals(list)
        }
    }

    /** Triangles added outside an erase (open holes closed), kept with the step being made. */
    private var addedNow = IntList()

    /**
     * Closes the holes the model already had: every edge with no triangle on its other side.
     * Each hole gets the same smooth skin an erase leaves. Returns how many holes were closed.
     */
    private fun closeOpen(): Int {
        neighbours()
        val ra = IntList(); val rb = IntList(); val rt = IntList(); val rca = IntList(); val rcb = IntList()
        for (t in 0 until nt) if (alive[t]) for (e in 0..2) {
            val x = idx[t * 3 + e]; val y = idx[t * 3 + (e + 1) % 3]
            if (hasTwin(x, y)) continue
            // The patch runs the other way along the edge: y -> x.
            ra.add(y); rb.add(x); rt.add(t); rca.add((e + 1) % 3); rcb.add(e)
        }
        if (ra.size == 0) return 0
        val before = nt
        val a = ra.toArray(); val b = rb.toArray()
        val added = patch(a, b, rt.toArray(), rca.toArray(), rcb.toArray())
        for (t in added) addedNow.add(t)
        if (added.isNotEmpty()) rebuild()
        return if (nt > before) holesIn(a, b) else 0
    }

    /** How many separate loops the rim edges a -> b form. */
    private fun holesIn(a: IntArray, b: IntArray): Int {
        val verts = slots(a, b)
        val parent = IntArray(verts.size) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (i in a.indices) { val x = find(slot[a[i]]); val y = find(slot[b[i]]); if (x != y) parent[y] = x }
        val seen = BooleanArray(verts.size)
        var loops = 0
        for (v in a) { val r = find(slot[v]); if (!seen[r]) { seen[r] = true; loops++ } }
        unslot(verts)
        return loops
    }

    /** One gentle smoothing of the whole model, as a single step. */
    @Synchronized fun smoothAll() {
        endStroke()
        val live = IntList()
        for (v in 0 until nv) if (degree[v] > 0) live.add(v)
        val all = live.toArray()
        smooth(Pick(all, FloatArray(all.size) { 1f }, 0f), 0.6f)
        endStroke()
    }

    /** Closes the stroke in progress so that [undo] takes it back as one. */
    @Synchronized fun endStroke() {
        if (killed.size == 0 && moved.size == 0 && addedNow.size == 0) return
        val m = moved.toArray()
        for (v in m) touched[v] = false
        val gone = killed.toArray()
        val added = (if (gone.isNotEmpty()) close(gone) else IntArray(0)) + addedNow.toArray()
        addedNow = IntList()
        if (added.isNotEmpty()) rebuild()
        val now = FloatArray(m.size * 3)
        for ((i, v) in m.withIndex()) { now[i * 3] = positions[v * 3]; now[i * 3 + 1] = positions[v * 3 + 1]; now[i * 3 + 2] = positions[v * 3 + 2] }
        steps.add(Step(gone, added, m, old.toArray(), now))
        // Up to 30 steps, and no more than MAX_UNDO_BYTES: on a dense model "smooth all" alone keeps
        // several MB, and the history once held a third of the app's memory.
        var bytes = 0L
        for (st in steps) bytes += st.bytes
        while (steps.size > 30 || (steps.size > 1 && bytes > MAX_UNDO_BYTES)) bytes -= steps.removeAt(0).bytes
        undone.clear()
        strokeNormals = null; plane = null; held = null
        killed = IntList(); moved = IntList(); old = FloatList()
    }

    /** Keeps the biggest connected piece and removes the rest. Returns how many pieces went. */
    @Synchronized fun removeLoose(): Int = removeLooseQuiet().also { endStroke() }

    /** [removeLoose] that leaves the step open, so more can join it. */
    private fun removeLooseQuiet(): Int {
        endStroke()
        val parent = IntArray(nv) { it }
        fun find(x: Int): Int { var r = x; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        for (t in 0 until nt) if (alive[t]) {
            val a = find(idx[t * 3]); val b = find(idx[t * 3 + 1]); val c = find(idx[t * 3 + 2])
            parent[b] = a; parent[c] = a
        }
        val size = IntArray(nv)
        var pieces = 0
        for (t in 0 until nt) if (alive[t]) { val r = find(idx[t * 3]); if (size[r]++ == 0) pieces++ }
        if (pieces == 0) return 0
        var keep = 0
        for (v in 0 until nv) if (size[v] > size[keep]) keep = v
        for (t in 0 until nt) if (alive[t] && find(idx[t * 3]) != keep) kill(t)
        if (killed.size > 0) rebuild()
        return pieces - 1
    }

    /** Takes back the last stroke. False when there is nothing to take back. */
    @Synchronized fun undo(): Boolean {
        endStroke()
        if (steps.isEmpty()) return false
        val s = steps.removeAt(steps.size - 1)
        nStart = IntArray(0)
        for (t in s.added) { alive[t] = false; for (e in 0..2) degree[idx[t * 3 + e]]-- }
        for (t in s.killed) { alive[t] = true; for (e in 0..2) degree[idx[t * 3 + e]]++ }
        for ((i, v) in s.moved.withIndex()) { positions[v * 3] = s.old[i * 3]; positions[v * 3 + 1] = s.old[i * 3 + 1]; positions[v * 3 + 2] = s.old[i * 3 + 2] }
        undone.add(s)
        live = null
        rebuild()
        return true
    }

    /** Does again the stroke that [undo] took back. */
    @Synchronized fun redo(): Boolean {
        if (undone.isEmpty()) return false
        val s = undone.removeAt(undone.size - 1)
        for (t in s.killed) { alive[t] = false; for (e in 0..2) degree[idx[t * 3 + e]]-- }
        for (t in s.added) { alive[t] = true; for (e in 0..2) degree[idx[t * 3 + e]]++ }
        for ((i, v) in s.moved.withIndex()) { positions[v * 3] = s.new[i * 3]; positions[v * 3 + 1] = s.new[i * 3 + 1]; positions[v * 3 + 2] = s.new[i * 3 + 2] }
        steps.add(s)
        nStart = IntArray(0); live = null
        rebuild()
        return true
    }

    private fun rebuild() {
        var live = 0
        for (t in 0 until nt) if (alive[t]) live++
        val out = IntArray(live * 3)
        var k = 0
        for (t in 0 until nt) if (alive[t]) { out[k++] = idx[t * 3]; out[k++] = idx[t * 3 + 1]; out[k++] = idx[t * 3 + 2] }
        indices = out
    }

    /** Normals for [positions] as they are now. */
    @Synchronized fun normals(): FloatArray = MeshTools.normals(positions.copyOf(nv * 3), indices).also { live = it }

    /** The cleaned mesh: unused vertices dropped, colors and texture carried over. */
    @Synchronized fun result(): Mesh {
        endStroke()
        val map = IntArray(nv) { -1 }
        var n = 0
        for (v in 0 until nv) if (degree[v] > 0) map[v] = n++
        val pos = FloatArray(n * 3); val col = FloatArray(n * 3)
        for (v in 0 until nv) {
            val m = map[v]; if (m < 0) continue
            for (c in 0..2) { pos[m * 3 + c] = positions[v * 3 + c]; col[m * 3 + c] = colors[v * 3 + c] }
        }
        var live = 0
        for (t in 0 until nt) if (alive[t]) live++
        val tri = IntArray(live * 3)
        val uvs = uv?.let { FloatArray(live * 6) }
        var k = 0
        for (t in 0 until nt) if (alive[t]) {
            for (e in 0..2) tri[k * 3 + e] = map[idx[t * 3 + e]]
            uvs?.let { System.arraycopy(uv!!, t * 6, it, k * 6, 6) }
            k++
        }
        return Mesh(pos, MeshTools.normals(pos, tri), col, tri).also {
            it.uvs = uvs; it.texture = if (uvs != null) src.texture else null; it.sizeMm = src.sizeMm
        }
    }
}
