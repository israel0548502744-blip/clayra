package com.triposr.mobile

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** OpenGL ES 3 viewer: drag to rotate, pinch to zoom, two fingers to pan. */
class MeshView(context: Context) : GLSurfaceView(context) {
    private companion object {
        /** One worker for every viewer, so an old viewer leaves no idle thread behind. */
        val work: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mesh-edit").apply { isDaemon = true } }
    }
    private val renderer = MeshRenderer()
    private var lastX = 0f
    private var lastY = 0f
    /** A second finger touched during this gesture (pan or pinch). */
    private var twoFingers = false
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            renderer.distance = (renderer.distance / d.scaleFactor).coerceIn(0.6f, 8f)
            requestRender()
            return true
        }
    })

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setZOrderOnTop(false)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private var lastMesh: Mesh? = null

    /**
     * Compose keeps a few removed layout nodes in an internal cache, and with them this view: a
     * heap dump after opening many projects found two old viewers alive, each holding a model.
     * Once off screen (the GL thread has ended by now) the view lets go of everything heavy.
     */
    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        lastMesh = null; editor = null; onBrush = null; onStroke = null
        renderer.spinStart = 0L; renderer.onSpinEnd = null
        renderer.forget()
    }

    // ---- touch-up (see MeshEditor): one finger rubs, two fingers move and zoom
    /** STRETCH is a panel of sliders: the finger turns the model meanwhile, like ROTATE. */
    enum class Tool { ROTATE, ERASE, SMOOTH, RAISE, SINK, FLATTEN, PULL, STRETCH }
    @Volatile var editor: MeshEditor? = null; private set
    var tool = Tool.ROTATE
    /** Brush radius in view pixels. */
    var brushPx = 60f
    /** Reach through the object instead of only the surface facing the camera. */
    var through = false
    /** How hard the shaping tools press, 0..1. */
    var strength = 0.5f
    /** This touch began beside the model: it turns the camera, whatever the tool. */
    private var beside = false
    /** Where the brush is, and whether it is down (for drawing the ring). */
    var onBrush: ((Float, Float, Boolean) -> Unit)? = null
    /** A stroke ended. */
    var onStroke: (() -> Unit)? = null
    private var multi = false
    private var stroked = false
    private val camera = FloatArray(16)
    private val queued = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var positionsDirty = false

    /** Starts touching up the mesh on show; drawn without its texture while this lasts. */
    fun startEdit(): MeshEditor? {
        val m = lastMesh ?: return null
        val e = MeshEditor(m)
        editor = e; tool = Tool.ERASE
        renderer.plain = true
        queueEvent { renderer.upload(m) }
        requestRender()
        return e
    }

    fun stopEdit() {
        if (editor == null) return
        editor = null; tool = Tool.ROTATE
        renderer.plain = false
        val m = lastMesh
        queueEvent { renderer.upload(m) }
        requestRender()
    }

    /**
     * Heavy editor work (closing an erase, auto-fix, smoothing everything, fresh normals) runs here,
     * one job at a time, so the screen never waits on it. Clayra 134 ran out of memory closing a
     * stroke on the UI thread; the editor's methods are synchronized, so a dab that comes while a
     * job runs simply waits its turn. Runs [job], shows the new state, then calls [done] on the UI thread.
     */
    fun runEdit(job: (MeshEditor) -> Unit = {}, done: ((ok: Boolean) -> Unit)? = null) {
        val e = editor ?: run { done?.invoke(false); return }
        work.execute {
            var ok = true
            try {
                job(e)
                val n = e.normals()
                val p = e.positions; val c = e.colors; val i = e.indices
                // Not if the touch-up was left meanwhile: the plain model is on show again.
                if (editor === e) queueEvent { if (editor === e) renderer.update(p, n, i, c) }
            } catch (t: Throwable) {
                ok = false
                CrashLog.error("edit", t)
            }
            post {
                requestRender()
                done?.invoke(ok)
            }
        }
    }

    /** Shows the editor's state: after undo or removing loose pieces. */
    fun refreshEdit() = runEdit()

    private fun push(e: MeshEditor, positions: Boolean) {
        if (positions) positionsDirty = true
        // One upload per frame at most, always of the newest state.
        if (queued.compareAndSet(false, true)) queueEvent {
            queued.set(false)
            val p = positionsDirty; positionsDirty = false
            renderer.update(if (p) e.positions else null, if (p) e.liveNormals() else null, e.indices)
        }
        requestRender()
    }

    private fun dab(e: MeshEditor, x: Float, y: Float) {
        renderer.cameraInto(camera)
        val p = e.pick(camera, width, height, x, y, brushPx, through)
        when (tool) {
            Tool.ERASE -> e.erase(p.verts)
            Tool.SMOOTH -> e.smooth(p, strength)
            Tool.RAISE -> e.push(p, 0.08f * strength)
            Tool.SINK -> e.push(p, -0.08f * strength)
            Tool.FLATTEN -> e.flatten(p, strength)
            Tool.ROTATE, Tool.STRETCH, Tool.PULL -> {}
        }
        stroked = true
        onBrush?.invoke(x, y, true)
        push(e, tool != Tool.ERASE)
    }

    // A pull: model units per screen pixel where the part was taken, and the last finger place.
    private var pullUnit = 0f
    private var pullX = 0f
    private var pullY = 0f
    private val axes = FloatArray(6)

    /** Takes hold of the part under the finger. */
    private fun take(e: MeshEditor, x: Float, y: Float) {
        renderer.cameraInto(camera)
        val p = e.pick(camera, width, height, x, y, brushPx, through)
        if (p.verts.isEmpty()) return
        e.grab(p)
        pullUnit = p.radius / brushPx; pullX = x; pullY = y
    }

    /** Moves the held part with the finger, across the screen as it is seen now. */
    private fun follow(e: MeshEditor, x: Float, y: Float) {
        if (pullUnit == 0f) return
        renderer.axesInto(axes)
        val dx = (x - pullX) * pullUnit; val dy = -(y - pullY) * pullUnit
        e.drag(axes[0] * dx + axes[3] * dy, axes[1] * dx + axes[4] * dy, axes[2] * dx + axes[5] * dy)
        pullX = x; pullY = y
        stroked = true
        onBrush?.invoke(x, y, true)
        push(e, true)
    }

    /** Handles a brush touch. False = not a brush gesture (two fingers, or beside the model): the camera has it. */
    private fun brushTouch(e: MeshEditor, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                multi = false; stroked = false; pullUnit = 0f
                renderer.cameraInto(camera)
                beside = e.pick(camera, width, height, ev.x, ev.y, minOf(brushPx, 28f), true).verts.isEmpty()
                if (!beside && tool == Tool.PULL) take(e, ev.x, ev.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> { multi = true; onBrush?.invoke(0f, 0f, false) }
            MotionEvent.ACTION_MOVE -> if (!multi && !beside) { if (tool == Tool.PULL) follow(e, ev.x, ev.y) else dab(e, ev.x, ev.y) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // A tap without a move is one dab; a touch that became two fingers is none.
                if (!multi && !beside && !stroked && tool != Tool.PULL && ev.actionMasked == MotionEvent.ACTION_UP) dab(e, ev.x, ev.y)
                onBrush?.invoke(0f, 0f, false)
                if (stroked) runEdit({ it.endStroke() }) { onStroke?.invoke() }
                else work.execute { e.endStroke() }
            }
        }
        return !multi && !beside
    }

    fun setMesh(mesh: Mesh?) {
        if (mesh === lastMesh) return
        lastMesh = mesh
        queueEvent { renderer.upload(mesh) }
        requestRender()
    }

    fun setOptions(colors: Boolean, wireframe: Boolean, lighting: Boolean, grid: Boolean, autoRotate: Boolean) {
        renderer.colors = colors
        renderer.wireframe = wireframe
        renderer.lighting = lighting
        renderer.grid = grid
        renderer.autoRotate = autoRotate
        renderMode = if (autoRotate || renderer.spinStart != 0L) RENDERMODE_CONTINUOUSLY else RENDERMODE_WHEN_DIRTY
        requestRender()
    }

    /**
     * Turns the model around once, slowly at both ends ([ms] long), as a fresh model opens. Any touch
     * stops it where it is.
     */
    fun spinOnce(ms: Long = 3000L) {
        renderer.spinMs = ms
        renderer.onSpinEnd = { post { if (renderer.spinStart == 0L && !renderer.autoRotate) renderMode = RENDERMODE_WHEN_DIRTY } }
        renderer.spinStart = SPIN_PENDING
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    private fun stopSpin() {
        if (renderer.spinStart == 0L) return
        renderer.spinStart = 0L
        if (!renderer.autoRotate) renderMode = RENDERMODE_WHEN_DIRTY
        CrashLog.log("Welcome turn stopped by a touch")
    }

    fun resetView() {
        renderer.yaw = 30f; renderer.pitch = 15f; renderer.distance = 2.4f
        renderer.panX = 0f; renderer.panY = 0f
        requestRender()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) stopSpin()
        scaleDetector.onTouchEvent(e)
        val ed = editor
        if (ed != null && tool != Tool.ROTATE && tool != Tool.STRETCH && brushTouch(ed, e)) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        // The centre of the fingers that stay down: on POINTER_UP the lifted finger is still in the
        // event, and counting it made the view jump on the next move.
        val lifting = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
        val down = (0 until e.pointerCount).filter { it != lifting }
        val x = down.map { e.getX(it) }.average().toFloat()
        val y = down.map { e.getY(it) }.average().toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = x; lastY = y; twoFingers = false }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                lastX = x; lastY = y
                if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) twoFingers = true
            }
            MotionEvent.ACTION_MOVE -> {
                // After a pan or pinch, the finger left on the screen turns nothing until all are lifted.
                if (e.pointerCount == 1 && twoFingers) { lastX = x; lastY = y; return true.also { parent?.requestDisallowInterceptTouchEvent(true) } }
                if (e.pointerCount == 1) {
                    renderer.yaw += (x - lastX) * 0.4f
                    renderer.pitch = (renderer.pitch + (y - lastY) * 0.4f).coerceIn(-89f, 89f)
                } else {
                    val k = renderer.distance / height
                    // The camera moves against the fingers, so the model follows them.
                    renderer.panX -= (x - lastX) * k
                    renderer.panY += (y - lastY) * k
                }
                lastX = x; lastY = y
                requestRender()
            }
        }
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }
}

/**
 * One native upload buffer for every viewer. A buffer per viewer is freed only when Java happens
 * to collect the old viewer, so opening one model after another grew native memory by ~15 MB
 * each time (seen in the CI stress test). Uploads copy synchronously, so sharing is safe as long
 * as two GL threads don't fill it at once: callers hold the lock around fill + glBufferData.
 */
internal object Scratch {
    private var buf: ByteBuffer? = null
    val lock = Any()
    fun get(bytes: Int): ByteBuffer {
        val b = buf?.takeIf { it.capacity() >= bytes }
            ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { buf = it }
        b.clear()
        return b
    }
}

internal const val SPIN_PENDING = -1L

internal class MeshRenderer : GLSurfaceView.Renderer {
    @Volatile var yaw = 30f
    @Volatile var pitch = 15f
    @Volatile var distance = 2.4f
    @Volatile var panX = 0f
    @Volatile var panY = 0f
    @Volatile var colors = true
    @Volatile var wireframe = false
    @Volatile var lighting = true
    @Volatile var grid = true
    @Volatile var autoRotate = false

    // ---- one welcome turn (fresh models): starts on the first frame that has the model, ends after [spinMs]
    /** 0 = no turn; [SPIN_PENDING] = starts on the next frame with the model; else the start (nanoTime). */
    @Volatile var spinStart = 0L
    @Volatile var spinMs = 3000L
    private var spinFrom = 0f
    /** Called on the GL thread when a turn ends by itself. */
    @Volatile var onSpinEnd: (() -> Unit)? = null

    private fun spinStep() {
        val s = spinStart
        if (s == 0L || indexCount == 0) return
        val now = System.nanoTime()
        if (s == SPIN_PENDING) { spinFrom = yaw; spinStart = now; return }
        val t = (now - s) / 1e6f / spinMs
        yaw = spinFrom + 360f * ResultHints.spinEase(t)
        if (t >= 1f) { yaw = spinFrom; spinStart = 0L; onSpinEnd?.invoke() }
    }

    private var program = 0
    private val vbo = IntArray(7) // pos, normal, color, tri idx, line idx, grid, uv
    private val tex = IntArray(1)
    private var textured = false
    private var indexCount = 0
    private var lineCount = 0
    private var gridCount = 0
    private var floorY = -0.5f
    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private var current: Mesh? = null
    /** Draw without the baked texture (the touch-up changes the shared vertices). */
    @Volatile var plain = false
    /** Triangles the wireframe is built from, only when it is first shown (it doubles the memory). */
    private var lineSource: IntArray? = null

    /** The shared upload buffer of at least [bytes] (GL thread; see [Scratch]). */
    private fun room(bytes: Int): ByteBuffer = Scratch.get(bytes)

    /** Replaces parts of what is drawn (GL thread). Null = leave as is. */
    fun update(positions: FloatArray?, normals: FloatArray?, indices: IntArray?, colors: FloatArray? = null) {
        synchronized(Scratch.lock) {
            if (program == 0) return
            for ((slot, data) in listOf(0 to positions, 1 to normals, 2 to colors)) {
                if (data == null) continue
                val b = room(data.size * 4); b.asFloatBuffer().put(data)
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[slot])
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, b, GLES30.GL_DYNAMIC_DRAW)
            }
            if (indices != null) {
                val b = room(maxOf(indices.size * 4, 4)); b.asIntBuffer().put(indices)
                GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[3])
                GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 4, b, GLES30.GL_DYNAMIC_DRAW)
                indexCount = indices.size
                lineCount = 0
                lineSource = indices
            }
        }
    }

    /** The screen's right (0..2) and up (3..5) directions in model space, as the model is turned now. */
    fun axesInto(out: FloatArray) {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        Matrix.rotateM(m, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, yaw, 0f, 1f, 0f)
        // The model turns by m: a screen direction d is m's transpose times d (column-major rows).
        out[0] = m[0]; out[1] = m[4]; out[2] = m[8]
        out[3] = m[1]; out[4] = m[5]; out[5] = m[9]
    }

    /** The camera matrix as drawn, for finding what is under a finger (any thread). */
    fun cameraInto(out: FloatArray) {
        val v = FloatArray(16); val m = FloatArray(16); val vm = FloatArray(16)
        Matrix.setLookAtM(v, 0, panX, panY + 0.1f, distance, panX, panY, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(m, 0)
        Matrix.rotateM(m, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, yaw, 0f, 1f, 0f)
        Matrix.multiplyMM(vm, 0, v, 0, m, 0)
        Matrix.multiplyMM(out, 0, proj, 0, vm, 0)
    }

    /** Drops the model after the GL thread is gone (no GL calls). */
    fun forget() { current = null; lineSource = null }

    fun upload(mesh: Mesh?) {
        synchronized(Scratch.lock) {
            current = mesh
            indexCount = 0
            lineCount = 0
            lineSource = null
            textured = false
            if (mesh == null || program == 0) return
            // One reused native buffer: a fresh direct buffer per array is freed only when the Java
            // heap happens to be collected, and opening a few dense models piled up hundreds of MB.
            fun fbuf(a: FloatArray) = room(a.size * 4).also { it.asFloatBuffer().put(a) }
            fun ibuf(a: IntArray) = room(maxOf(a.size * 4, 4)).also { it.asIntBuffer().put(a) }
            // A baked texture needs one vertex per (vertex, UV) pair; otherwise draw the shared vertices.
            val t = if (plain) null else mesh.texturedArrays()
            val indices = t?.indices ?: mesh.indices
            val arrays = if (t != null) listOf(0 to t.positions, 1 to t.normals, 6 to t.uvs)
                else listOf(0 to mesh.positions, 1 to mesh.normals, 2 to mesh.colors)
            for ((slot, data) in arrays) {
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[slot])
                GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, fbuf(data), GLES30.GL_STATIC_DRAW)
            }
            if (t != null) {
                val texture = mesh.texture!!
                val rgba = room(texture.pixels.size * 4)
                for (c in texture.pixels) { rgba.put((c shr 16).toByte()); rgba.put((c shr 8).toByte()); rgba.put(c.toByte()); rgba.put(-1) }
                rgba.position(0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, texture.size, texture.size, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, rgba)
                // No mipmaps: lower levels would blend neighbouring atlas cells.
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
                textured = true
            }
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[3])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 4, ibuf(indices), GLES30.GL_STATIC_DRAW)
            indexCount = indices.size

            lineSource = indices

            floorY = Float.MAX_VALUE
            for (v in 0 until mesh.vertexCount) floorY = minOf(floorY, mesh.positions[v * 3 + 1])
            buildGrid()
        }
    }

    /** Edges of [lineSource], drawn as the wireframe; built the first time it is shown. */
    private fun buildLines() {
        synchronized(Scratch.lock) {
            val indices = lineSource ?: return
            val lines = IntArray(indices.size * 2)
            for (tri in 0 until indices.size / 3) for (e in 0..2) {
                lines[tri * 6 + e * 2] = indices[tri * 3 + e]
                lines[tri * 6 + e * 2 + 1] = indices[tri * 3 + (e + 1) % 3]
            }
            val b = room(maxOf(lines.size * 4, 4)); b.asIntBuffer().put(lines)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[4])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, lines.size * 4, b, GLES30.GL_STATIC_DRAW)
            lineCount = lines.size
        }
    }

    private fun buildGrid() {
        synchronized(Scratch.lock) {
            val g = ArrayList<Float>()
            val n = 10; val s = 0.1f
            for (i in -n..n) {
                g += listOf(i * s, floorY, -n * s, i * s, floorY, n * s)
                g += listOf(-n * s, floorY, i * s, n * s, floorY, i * s)
            }
            gridCount = g.size / 3
            val arr = g.toFloatArray()
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[5])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, arr.size * 4,
                room(arr.size * 4).also { it.asFloatBuffer().put(arr) },
                GLES30.GL_STATIC_DRAW)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (BuildConfig.LAB) GLES30.glClearColor(0.06f, 0.035f, 0.02f, 1f) else GLES30.glClearColor(0.035f, 0.024f, 0.09f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        program = link(
            """#version 300 es
            layout(location=0) in vec3 aPos;
            layout(location=1) in vec3 aNormal;
            layout(location=2) in vec3 aColor;
            layout(location=3) in vec2 aUv;
            uniform mat4 uMvp; uniform mat4 uModel;
            out vec3 vNormal; out vec3 vColor; out vec2 vUv;
            void main() {
                vNormal = mat3(uModel) * aNormal;
                vColor = aColor;
                vUv = aUv;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }""",
            """#version 300 es
            precision mediump float;
            in vec3 vNormal; in vec3 vColor; in highp vec2 vUv;
            uniform int uFlat; uniform vec4 uFlatColor; uniform int uUseColor; uniform int uLight;
            uniform int uTextured; uniform sampler2D uTex;
            out vec4 fragColor;
            void main() {
                if (uFlat == 1) { fragColor = uFlatColor; return; }
                vec3 base = uUseColor == 0 ? vec3(0.82, 0.82, 0.86)
                    : uTextured == 1 ? texture(uTex, vUv).rgb : vColor;
                if (uLight == 0) { fragColor = vec4(base, 1.0); return; }
                vec3 n = normalize(vNormal);
                if (!gl_FrontFacing) n = -n;
                float key = max(dot(n, normalize(vec3(0.4, 0.8, 1.0))), 0.0);
                float rim = max(dot(n, normalize(vec3(-0.6, 0.2, -0.8))), 0.0);
                vec3 c = base * (0.38 + 0.62 * key) + vec3(0.45, 0.3, 1.0) * 0.18 * rim;
                fragColor = vec4(c, 1.0);
            }""")
        GLES30.glGenBuffers(vbo.size, vbo, 0)
        GLES30.glGenTextures(1, tex, 0)
        upload(current) // the GL context is new, re-upload the mesh if we already have one
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        Matrix.perspectiveM(proj, 0, 40f, width.toFloat() / height, 0.05f, 50f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (indexCount == 0 && current == null) return
        if (autoRotate) yaw += 0.4f
        spinStep()
        Matrix.setLookAtM(view, 0, panX, panY + 0.1f, distance, panX, panY, 0f, 0f, 1f, 0f)
        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f)
        Matrix.multiplyMM(mvp, 0, view, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, proj, 0, mvp.copyOf(), 0)

        GLES30.glUseProgram(program)
        fun loc(n: String) = GLES30.glGetUniformLocation(program, n)
        GLES30.glUniformMatrix4fv(loc("uMvp"), 1, false, mvp, 0)
        GLES30.glUniformMatrix4fv(loc("uModel"), 1, false, model, 0)

        if (grid) {
            GLES30.glUniform1i(loc("uFlat"), 1)
            GLES30.glDisableVertexAttribArray(1); GLES30.glDisableVertexAttribArray(2); GLES30.glDisableVertexAttribArray(3)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[5])
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, 0)
            if (BuildConfig.LAB) GLES30.glUniform4f(loc("uFlatColor"), 1f, 0.6f, 0.3f, 0.22f) else GLES30.glUniform4f(loc("uFlatColor"), 0.62f, 0.5f, 1f, 0.22f)
            GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridCount)
        }

        GLES30.glUniform1i(loc("uFlat"), 0)
        GLES30.glUniform1i(loc("uUseColor"), if (colors) 1 else 0)
        GLES30.glUniform1i(loc("uLight"), if (lighting) 1 else 0)
        GLES30.glUniform1i(loc("uTextured"), if (textured) 1 else 0)
        for (slot in 0..1) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[slot])
            GLES30.glEnableVertexAttribArray(slot)
            GLES30.glVertexAttribPointer(slot, 3, GLES30.GL_FLOAT, false, 0, 0)
        }
        if (textured) {
            GLES30.glDisableVertexAttribArray(2)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[6])
            GLES30.glEnableVertexAttribArray(3)
            GLES30.glVertexAttribPointer(3, 2, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
            GLES30.glUniform1i(loc("uTex"), 0)
        } else {
            GLES30.glDisableVertexAttribArray(3)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[2])
            GLES30.glEnableVertexAttribArray(2)
            GLES30.glVertexAttribPointer(2, 3, GLES30.GL_FLOAT, false, 0, 0)
        }
        GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
        GLES30.glPolygonOffset(1f, 1f)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[3])
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indexCount, GLES30.GL_UNSIGNED_INT, 0)
        GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)

        if (wireframe && lineCount == 0 && lineSource != null) buildLines()
        if (wireframe && lineCount > 0) {
            GLES30.glUniform1i(loc("uFlat"), 1)
            if (BuildConfig.LAB) GLES30.glUniform4f(loc("uFlatColor"), 1f, 0.55f, 0.25f, 0.55f) else GLES30.glUniform4f(loc("uFlatColor"), 0.55f, 0.4f, 1f, 0.55f)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, vbo[4])
            GLES30.glDrawElements(GLES30.GL_LINES, lineCount, GLES30.GL_UNSIGNED_INT, 0)
        }
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        return p
    }
}
