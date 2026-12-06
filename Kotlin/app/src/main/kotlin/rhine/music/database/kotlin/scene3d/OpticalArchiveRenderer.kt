package rhine.music.database.kotlin.scene3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.EGL14
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import rhine.music.database.kotlin.protocol.AaMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 纯 Kotlin OpenGL ES 3.0 3D 光学 CD 架渲染器。
 * 不依赖任何 C++ 渲染封装或 Qt，直接驱动 EGL / GLES30：
 *   1. RGBA16F（回退 RGBA8）HDR 离屏帧缓冲 + 深度缓冲
 *   2. 实例化背景 CD 槽位 + 前景聚焦列完整透光盒体与旋转封面圆盘
 *   3. 1024^2 Mip 图集 + 3D 烘焙光场纹理 + 法线响应图集
 *   4. 全屏 ACES Filmic 色调映射 + sRGB 输出与底部亚克力渐变过渡
 */
class OpticalArchiveRenderer(
    private val context: Context,
    val controller: OpticalSceneController,
) : GLSurfaceView.Renderer {
    companion object {
        private const val TAG = "RhineOpticalGLES3"

        /** 每帧最多上传的封面 / 标签纹理数：把切换栏位时的纹理洪峰摊到后面几帧。 */
        private const val MAX_COVER_UPLOADS_PER_FRAME = 2
        private const val MAX_LABEL_UPLOADS_PER_FRAME = 2
        private const val FLOATS_PER_VERTEX = 8
        private const val VERTEX_STRIDE_BYTES = FLOATS_PER_VERTEX * 4
        private const val FLOATS_PER_INSTANCE = 20
        private const val INSTANCE_STRIDE_BYTES = FLOATS_PER_INSTANCE * 4

        /** 背景 CD 架只画这三只壳体部件（完整表面着色器里的 type 3 / 4 / 5）。 */
        private val RACK_SHELL_PARTS = setOf("Frosted_Polymer", "Ivory_Edges", "Optical_Diffuser")

        /** 「当前曲目」标签在请求队列里的保留键：真实封面键都是 ≥ 0。 */
        private const val ACTIVE_LABEL_ID = -1
    }

    // ------------------------------------------------------------------
    // 按需渲染：重绘请求
    // ------------------------------------------------------------------

    /**
     * 请求重绘的回调（视图注册为 GLSurfaceView.requestRender()）。
     * 可从任意线程调用；这里保证不抛异常、不阻塞。
     */
    @Volatile
    var onInvalidate: (() -> Unit)? = null

    /** 触发一次重绘：封面 / 标签是异步到达的，不触发就会出现「封面不刷新」。 */
    private fun requestRedraw() {
        val callback = onInvalidate ?: return
        runCatching { callback() }
    }

    // ------------------------------------------------------------------
    // 渲染设置项：改动后必须重绘一帧才生效（视图按需渲染，不会有「下一帧」兜底）。
    // ------------------------------------------------------------------

    @Volatile
    private var renderScalePercentState: Int = 85

    /** 渲染分辨率倍率（百分比）。 */
    var renderScalePercent: Int
        get() = renderScalePercentState
        set(value) {
            renderScalePercentState = value
            requestRedraw()
        }

    @Volatile
    private var aaModeState: AaMode = AaMode.OFF

    /** 抗锯齿模式（OFF / FXAA / SSAA / TAA / FSR）。 */
    var aaMode: AaMode
        get() = aaModeState
        set(value) {
            aaModeState = value
            requestRedraw()
        }

    @Volatile
    private var aaScalePercentState: Int = 125

    /** SSAA 倍率（百分比）。 */
    var aaScalePercent: Int
        get() = aaScalePercentState
        set(value) {
            aaScalePercentState = value
            requestRedraw()
        }

    @Volatile
    private var fsrSharpnessPercentState: Int = 50

    /** FSR 的 RCAS 锐化强度（百分比）。 */
    var fsrSharpnessPercent: Int
        get() = fsrSharpnessPercentState
        set(value) {
            fsrSharpnessPercentState = value
            requestRedraw()
        }

    @Volatile
    private var profilingEnabledState: Boolean = false

    /** 渲染剖析开关：开启后在每个绘制段后调用 glFinish()，把每段的
     * 「CPU 提交」与「等待 GPU 完成」拆开计时，每 30 帧往 logcat 输出一行汇总。
     * glFinish 会明显拖慢帧率，只在测量时打开。 */
    var profilingEnabled: Boolean
        get() = profilingEnabledState
        set(value) {
            profilingEnabledState = value
            requestRedraw()
        }

    /** 最近一次剖析汇总，供界面读取。 */
    @Volatile
    var lastProfileSummary: String = ""
        private set

    private val profileNames = arrayOf("prep", "floor", "rack", "hero", "post")
    private val profileSubmitNs = LongArray(profileNames.size)
    private val profileFinishNs = LongArray(profileNames.size)
    private var profileFrames = 0
    private var profileFrameNs = 0L
    private var profileLastFrameAt = 0L

    @Volatile
    private var archiveMaskAlphaState: Float = 0.50f

    /** 归档遮罩透明度。 */
    var archiveMaskAlpha: Float
        get() = archiveMaskAlphaState
        set(value) {
            archiveMaskAlphaState = value
            requestRedraw()
        }

    @Volatile
    private var vsyncEnabledState: Boolean = true

    /** 垂直同步开关。 */
    var vsyncEnabled: Boolean
        get() = vsyncEnabledState
        set(value) {
            vsyncEnabledState = value
            requestRedraw()
        }

    private var appliedVsync: Boolean? = null

    @Volatile
    private var clearCoversRequested = false

    @Volatile
    var lastHeroCount: Int = 0
        private set

    @Volatile
    var lastRackCount: Int = 0
        private set

    @Volatile
    var lastRenderWidth: Int = 0
        private set

    @Volatile
    var lastRenderHeight: Int = 0
        private set

    private var assets: BakedAssets? = null

    private var surfaceProgram = 0
    private var finalProgram = 0
    /** 背景 CD 架的精简表面着色器；创建失败时为 0，机架退回完整表面着色器。 */
    private var rackProgram = 0
    private var taaProgram = 0
    private var easuProgram = 0
    private var rcasProgram = 0
    private var globalUbo = 0
    private var surfaceUbo = 0

    private var cassetteVao = 0
    private var cassetteVbo = 0
    private var cassetteEbo = 0
    private var cassetteInstanceVbo = 0

    private var heroSingleInstanceVbo = 0
    private var floorVao = 0
    private var floorVbo = 0
    private var discPrintVao = 0
    private var discPrintVbo = 0
    private var discPrintCount = 0
    private var discBodyVao = 0
    private var discBodyVbo = 0
    private var discBodyCount = 0
    private var discHubVao = 0
    private var discHubVbo = 0
    private var discHubCount = 0
    private var quadVao = 0

    private var surfaceAtlasTex = 0
    private var lightAtlasTex = 0
    private var normalAtlasTex = 0
    private var whiteTex = 0
    private var placeholderCoverTex = 0
    private var activeCoverTex = 0
    private val coverTexBySong = object : LinkedHashMap<Int, Int>(72, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Int>): Boolean {
            if (size > 64) {
                GLES30.glDeleteTextures(1, intArrayOf(eldest.value), 0)
                uploadedCoverRefs.remove(eldest.key)
                return true
            }
            return false
        }
    }

    @Volatile
    private var pendingCoverBitmap: Bitmap? = null
    private val pendingSongCovers = ConcurrentLinkedQueue<Pair<Int, Bitmap>>()

    /** 封面键 → 已上传位图的弱引用：同一张位图重复投递时不再重传（切换栏位时会重复投递几十张）。 */
    private val uploadedCoverRefs = HashMap<Int, java.lang.ref.WeakReference<Bitmap>>()
    private var activeCoverRef: java.lang.ref.WeakReference<Bitmap>? = null

    // ---- 曲目标签（CD 盒正面的贴纸）----

    private var labelPlaneVao = 0
    private var labelPlaneVbo = 0
    private var labelPlaneCount = 0

    /** 「当前曲目」的标签纹理：选中卡片缺自己的标签时回落到它。 */
    private var activeLabelTex = 0

    /** 封面键 → 最近一次登记的标签内容；上下文重建后据此重新生成纹理。 */
    private val labelContentBySong = LinkedHashMap<Int, LabelContent>()

    /** 封面键 → 该曲目的标签纹理。超过 64 条时淘汰最久未用的，并释放对应 GL 纹理。 */
    private val labelTexBySong = object : LinkedHashMap<Int, Int>(72, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Int>): Boolean {
            if (size > 64) {
                GLES30.glDeleteTextures(1, intArrayOf(eldest.value), 0)
                labelContentBySong.remove(eldest.key)
                return true
            }
            return false
        }
    }

    /** 最近一次登记的「当前曲目」标签内容。 */
    private var activeLabelContent: LabelContent? = null

    @Volatile
    private var clearLabelsRequested = false

    /** UI 线程投递、GL 线程消费的标签生成请求。 */
    private val pendingLabels = ConcurrentLinkedQueue<LabelRequest>()

    /** 一条标签内容：封面键 + 四段文字。 */
    private class LabelContent(
        val coverId: Int,
        val title: String,
        val artist: String,
        val kind: String,
        val id: String,
    ) {
        /** 修订号：内容没变就不重新生成位图（对应 Qt 的 labelRevision）。 */
        val revision: String get() = "$title|$artist|$kind|$id"
    }

    /** UI 线程投递的一条标签生成请求。 */
    private class LabelRequest(
        val coverId: Int,
        val title: String,
        val artist: String,
        val kind: String,
        val id: String,
    )

    private var fboId = 0
    private var fboColorTex = 0
    private var fboDepthRb = 0
    private var fboWidth = 0
    private var fboHeight = 0
    private var viewWidth = 1
    private var viewHeight = 1

    /** 一张颜色纹理 + 它的 FBO，按需重建。 */
    private class ColorTarget {
        var fbo = 0
        var tex = 0
        var width = 0
        var height = 0
    }

    /** HDR 场景经色调映射后的中间结果，TAA / FSR 的输入。 */
    private val ldrTarget = ColorTarget()

    /** TAA 历史双缓冲。 */
    private val taaHistory = arrayOf(ColorTarget(), ColorTarget())
    private var taaIndex = 0
    private var taaHistoryValid = false

    /** FSR 的 EASU 输出与 RCAS 输出（都是显示分辨率）。 */
    private val fsrTargets = arrayOf(ColorTarget(), ColorTarget())

    /** 深度拷贝：TAA 用它做相机重投影，避免把场景 FBO 的深度换成纹理。 */
    private var depthCopyFbo = 0
    private var depthCopyTex = 0
    private var depthCopyWidth = 0
    private var depthCopyHeight = 0

    private var jitterPhase = 0

    /** TAA / FSR 后处理着色器是否已创建；创建失败后不再重试。 */
    private var postProgramsReady = false
    private var postProgramsFailed = false

    /** 上一帧未抖动的 viewProj；null 表示没有可用历史。 */
    private var prevViewProj: Mat4? = null

    private val globalFloats = FloatArray(180)
    private val globalBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(180 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val surfaceFloats = FloatArray(32)
    private val surfaceBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(32 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val singleInstanceFloats = FloatArray(FLOATS_PER_INSTANCE)
    private val singleInstanceBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(INSTANCE_STRIDE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var rackInstanceBuffer: FloatBuffer =
        ByteBuffer.allocateDirect(256 * INSTANCE_STRIDE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** 背景实例排序用的 (距离位模式 << 32 | 序号) 键，复用避免每帧分配。 */
    private var rackSortKeys = LongArray(256)

    // FPS 采样供界面 HUD 展示
    @Volatile
    private var fpsValue: Int = 0

    /** 最近一次出帧的时刻（纳秒）。 */
    @Volatile
    private var lastFrameAtNs: Long = 0L

    /**
     * 当前帧率（最近 500 ms 采样）。
     * 按需渲染下超过 1 秒没有出帧就报 0，避免 HUD 一直显示停帧前的旧值。
     */
    val currentFps: Int
        get() {
            val last = lastFrameAtNs
            if (last == 0L) return 0
            return if (System.nanoTime() - last > 1_000_000_000L) 0 else fpsValue
        }

    @Volatile
    var rendererInfo: String = "GLES 3.0"
        private set

    private var fpsFrames = 0
    private var fpsTimerNs = System.nanoTime()

    private val darkColors: Map<String, Triple<Float, Float, Float>> by lazy {
        mapOf(
            "Frosted_Polymer" to BakedAssets.srgbHexToLinear(0x626B70),
            "Ivory_Edges" to BakedAssets.srgbHexToLinear(0x687277),
            "Optical_Diffuser" to BakedAssets.srgbHexToLinear(0x192226),
            "Titanium_Fasteners" to BakedAssets.srgbHexToLinear(0xB1B9BB),
            "Index_Inlay" to BakedAssets.srgbHexToLinear(0xC6A36B),
            "Printed_Label" to BakedAssets.srgbHexToLinear(0x303A3E),
            "Subsurface_Optics" to BakedAssets.srgbHexToLinear(0x939E9F),
            "Optical_Edges" to BakedAssets.srgbHexToLinear(0xBBC3BC),
            "Carbon_Ink" to BakedAssets.srgbHexToLinear(0xB6BDB8),
        )
    }
    private val fallbackDarkColor = BakedAssets.srgbHexToLinear(0x969F9F)

    private val highFrostedColor = BakedAssets.srgbHexToLinear(0xFFFDFA)
    private val highIvoryColor = BakedAssets.srgbHexToLinear(0xF0E7DF)
    private val highDiffuserColor = BakedAssets.srgbHexToLinear(0xE2DAD4)
    private val lowFrostedColor = BakedAssets.srgbHexToLinear(0xFFF7ED)
    private val lowIvoryColor = BakedAssets.srgbHexToLinear(0xFFF5E9)
    private val lowDiffuserColor = BakedAssets.srgbHexToLinear(0x806447)

    fun setCoverBitmap(bitmap: Bitmap?) {
        pendingCoverBitmap = bitmap
        requestRedraw()
    }

    /** 按封面键（栏 id × 10000 + 栏内曲目序号）缓存封面纹理，跨栏不冲突。 */
    fun setCoverForId(coverId: Int, bitmap: Bitmap) {
        pendingSongCovers.add(coverId to bitmap)
        requestRedraw()
    }

    fun clearCoverTextures() {
        clearCoversRequested = true
        requestRedraw()
    }

    /** GL 上下文重建后封面纹理句柄全部失效（位图在宿主手里，这里没有副本）。 */
    @Volatile
    private var coverTexturesLost = false

    /**
     * 宿主轮询用：上下文重建过就返回一次 true（只返回一次）。
     * 宿主据此把可见封面重新送一遍；在那之前唱盘退回占位封面。
     */
    fun consumeCoverTexturesLost(): Boolean {
        val lost = coverTexturesLost
        coverTexturesLost = false
        return lost
    }

    /**
     * GL 上下文重建后所有 GL 对象句柄都失效：封面纹理只清句柄、不按旧编号删除
     * （旧编号在新上下文里可能已经属于别的纹理，删掉会把别人的纹理删坏）。
     */
    private fun resetCoverTexturesForNewContext() {
        activeCoverTex = 0
        coverTexBySong.clear()
        uploadedCoverRefs.clear()
        activeCoverRef = null
        clearCoversRequested = false
        coverTexturesLost = true
    }

    /**
     * 登记某个封面键（栏 id × 10000 + 栏内曲目序号）对应的曲目标签。
     *
     * 可从 UI 线程任意时刻调用（包括 GL 表面还没建好的时候）：
     * 这里只入队，真正的位图生成与纹理上传在 GL 线程的 onDrawFrame 里做。
     */
    fun setLabelForId(coverId: Int, title: String, artist: String, kind: String, id: String) {
        pendingLabels.add(LabelRequest(coverId, title, artist, kind, id))
        requestRedraw()
    }

    /**
     * 登记「当前曲目」的标签：选中卡片没有自己的标签时回落到它。
     * 其余卡片没有自己的标签就整块不画，绝不借用别人的文字。
     */
    fun setActiveLabel(title: String, artist: String, kind: String, id: String) {
        pendingLabels.add(LabelRequest(ACTIVE_LABEL_ID, title, artist, kind, id))
        requestRedraw()
    }

    /** 清空全部标签纹理（换歌单 / 清缓存时调用）。 */
    fun clearLabelTextures() {
        clearLabelsRequested = true
        requestRedraw()
    }

    private fun desiredRenderDimensions(): Pair<Int, Int> {
        val base = renderScalePercent.coerceIn(50, 100) / 100f
        val aaMult = if (aaMode == AaMode.SSAA) aaScalePercent.coerceIn(100, 200) / 100f else 1f
        val effective = (base * aaMult).coerceIn(0.45f, 2.0f)
        val rw = max(1, (viewWidth * effective).toInt())
        val rh = max(1, (viewHeight * effective).toInt())
        return rw to rh
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        rendererInfo = buildString {
            append(GLES30.glGetString(GLES30.GL_RENDERER) ?: "OpenGL ES 3.0")
        }
        Log.i(TAG, "Surface created: $rendererInfo | ${GLES30.glGetString(GLES30.GL_VERSION)}")

        val loaded = BakedAssets.load(context.assets)
        assets = loaded
        if (loaded.slotCount > 0 && controller.trackCount <= 0) {
            controller.trackCount = 30
        }

        // 标签位图要用随包字体（RhineMiSans）：先装字体。
        LabelGlyphs.attach(context)
        // 上下文重建后所有纹理句柄都失效，按已登记的内容重新生成一遍。
        resetLabelTexturesForNewContext()

        surfaceProgram = createProgram(OpticalShaders.SURFACE_VERT, OpticalShaders.SURFACE_FRAG)
        finalProgram = createProgram(OpticalShaders.QUAD_VERT, OpticalShaders.FINAL_FRAG)
        // 机架精简着色器是可降级路径：个别驱动上编译失败时只让机架退回完整表面着色器，
        // 不能连带让整个应用起不来。
        rackProgram = 0
        runCatching {
            rackProgram = createProgram(OpticalShaders.RACK_VERT, OpticalShaders.RACK_FRAG)
        }.onFailure { error ->
            Log.e(TAG, "机架精简着色器创建失败，机架退回完整表面着色器", error)
            rackProgram = 0
        }
        // TAA / FSR 的着色器按需创建（见 ensurePostPrograms），不在启动时无条件编译：
        // 某个后处理着色器在个别驱动上编译失败时，不能连带让整个应用起不来。
        taaProgram = 0
        easuProgram = 0
        rcasProgram = 0
        postProgramsReady = false
        postProgramsFailed = false

        // 上下文重建后所有离屏目标都要重新分配：fbo 与 tex 必须一起清零。
        // 只清 fbo 不清 tex 的话，重建时 deleteColorTarget 会按旧编号去删，
        // 而旧编号在新上下文里可能已经属于别的纹理。
        for (target in arrayOf(ldrTarget, *taaHistory, *fsrTargets)) {
            target.fbo = 0
            target.tex = 0
            target.width = 0
            target.height = 0
        }
        depthCopyFbo = 0
        depthCopyTex = 0
        depthCopyWidth = 0
        depthCopyHeight = 0
        // HDR 场景目标同理：rebuildHdrFbo 在「尺寸没变」时会直接返回，
        // 不把句柄清零就会继续用旧上下文里的 fboColorTex 编号——最终合成那一遍
        // 会采到别的纹理，表现为整屏被拉花的贴图（上下文重建后必现）。
        fboId = 0
        fboColorTex = 0
        fboDepthRb = 0
        fboWidth = 0
        fboHeight = 0
        taaHistoryValid = false
        prevViewProj = null
        resetCoverTexturesForNewContext()

        bindUniformAndSamplers()
        createBuffersAndGeometry(loaded)
        createBakedTextures(loaded)

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        quadVao = vaos[0]

        // 上下文重建后至少要出一帧（按需渲染模式下不会有「自动的下一帧」）。
        requestRedraw()
    }

    /**
     * 首次用到 TAA / FSR 时才编译它们的后处理着色器。
     * 任一程序编译失败都只让这两个模式降级为「关闭」，不抛异常、不影响启动。
     */
    private fun ensurePostPrograms(): Boolean {
        if (postProgramsReady) return true
        if (postProgramsFailed) return false
        val ok = runCatching {
            taaProgram = createProgram(OpticalShaders.QUAD_VERT, OpticalShaders.TAA_FRAG)
            easuProgram = createProgram(OpticalShaders.QUAD_VERT, OpticalShaders.EASU_FRAG)
            rcasProgram = createProgram(OpticalShaders.QUAD_VERT, OpticalShaders.RCAS_FRAG)
            bindPostSamplers()
        }.onFailure { error ->
            Log.e(TAG, "TAA / FSR 着色器创建失败，抗锯齿降级为关闭", error)
        }.isSuccess
        if (ok) {
            postProgramsReady = true
        } else {
            postProgramsFailed = true
            taaProgram = 0
            easuProgram = 0
            rcasProgram = 0
        }
        return ok
    }

    private fun bindPostSamplers() {
        GLES30.glUseProgram(taaProgram)
        val tgIdx = GLES30.glGetUniformBlockIndex(taaProgram, "GlobalBlock")
        if (tgIdx >= 0) GLES30.glUniformBlockBinding(taaProgram, tgIdx, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(taaProgram, "currentColor"), 2)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(taaProgram, "historyColor"), 3)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(taaProgram, "depthTex"), 4)

        GLES30.glUseProgram(easuProgram)
        val egIdx = GLES30.glGetUniformBlockIndex(easuProgram, "GlobalBlock")
        if (egIdx >= 0) GLES30.glUniformBlockBinding(easuProgram, egIdx, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(easuProgram, "color"), 2)

        GLES30.glUseProgram(rcasProgram)
        val rgIdx = GLES30.glGetUniformBlockIndex(rcasProgram, "GlobalBlock")
        if (rgIdx >= 0) GLES30.glUniformBlockBinding(rcasProgram, rgIdx, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(rcasProgram, "color"), 2)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = max(1, width)
        viewHeight = max(1, height)
        val (rw, rh) = desiredRenderDimensions()
        rebuildHdrFbo(rw, rh)
        // 渲染分辨率可能变了：重绘一帧让新尺寸生效。
        requestRedraw()
    }

    override fun onDrawFrame(gl: GL10?) {
        val loaded = assets ?: return
        if (appliedVsync != vsyncEnabled) {
            appliedVsync = vsyncEnabled
            runCatching {
                EGL14.eglSwapInterval(EGL14.eglGetCurrentDisplay(), if (vsyncEnabled) 1 else 0)
            }
        }
        val (rw, rh) = desiredRenderDimensions()
        if (rw != fboWidth || rh != fboHeight) {
            rebuildHdrFbo(rw, rh)
        }
        lastRenderWidth = rw
        lastRenderHeight = rh

        uploadPendingCoverIfAny()
        uploadPendingLabelsIfAny()

        val snap = controller.stepAndBuildFrame(viewWidth, viewHeight)
        lastHeroCount = snap.heroActors.size
        lastRackCount = snap.rackInstances.instanceCount
        val mode = aaMode
        // 后处理着色器按需创建；创建失败时这两个模式自动退回「关闭」路径。
        val postReady = (mode == AaMode.TAA || mode == AaMode.FSR) && ensurePostPrograms()
        val useTaa = postReady && mode == AaMode.TAA
        val useFsr = postReady && mode == AaMode.FSR
        // TAA 靠亚像素抖动换采样密度；FSR1 是纯空间滤波，不需要抖动。
        val projection = if (useTaa) {
            val (jx, jy) = nextJitter()
            applyJitter(snap.projection, jx, jy)
        } else {
            jitterPhase = 0
            snap.projection
        }
        uploadGlobals(snap, projection)
        val unjitteredViewProj = snap.projection * snap.view
        val prof = profilingEnabled
        var tp = if (prof) System.nanoTime() else 0L
        if (prof) tp = profileMark(0, tp)

        // 1. 离屏 HDR 场景绘制
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
        GLES30.glViewport(0, 0, fboWidth, fboHeight)
        GLES30.glClearColor(
            snap.backgroundColor.x,
            snap.backgroundColor.y,
            snap.backgroundColor.z,
            1f,
        )
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        GLES30.glUseProgram(surfaceProgram)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 1, surfaceUbo)

        bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, surfaceAtlasTex)
        bindTexture(GLES30.GL_TEXTURE3, GLES30.GL_TEXTURE_3D, lightAtlasTex)
        bindTexture(GLES30.GL_TEXTURE4, GLES30.GL_TEXTURE_2D, whiteTex)
        bindTexture(GLES30.GL_TEXTURE5, GLES30.GL_TEXTURE_2D, placeholderCoverTex)
        bindTexture(GLES30.GL_TEXTURE6, GLES30.GL_TEXTURE_2D, normalAtlasTex)

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glFrontFace(GLES30.GL_CW)

        // 1a. 地板
        drawFloor(snap)
        if (prof) tp = profileMark(1, tp)

        // 1b. 背景密集 CD 架实例化不透明绘制（Frosted / Ivory / Diffuser）
        drawRackInstances(loaded, snap)
        if (prof) tp = profileMark(2, tp)

        // 1c. 前景焦点列 CD 盒（保留完整细节 + 半透明磨砂玻璃 + 旋转封面圆盘）
        drawHeroActors(loaded, snap)
        if (prof) tp = profileMark(3, tp)

        // 2. 后处理与呈现
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
        if (useTaa || useFsr) {
            // 2a. HDR 场景 → 色调映射后的 LDR 中间结果（渲染分辨率）。
            ensureColorTarget(ldrTarget, fboWidth, fboHeight)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ldrTarget.fbo)
            GLES30.glViewport(0, 0, fboWidth, fboHeight)
            GLES30.glUseProgram(finalProgram)
            GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
            bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, fboColorTex)
            bindTexture(GLES30.GL_TEXTURE7, GLES30.GL_TEXTURE_2D, whiteTex)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "useAa"), 0f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "skipAcrylic"), 1f)
            drawFullscreenQuad()

            // 2b. 时域累积（TAA）或边缘自适应放大 + 锐化（FSR）。
            val aaTex = if (useTaa) resolveTaa(unjitteredViewProj) else resolveFsr()

            // 2c. 呈现：主色取 AA 结果，底部亚克力过渡仍然采 HDR 场景。
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, viewWidth, viewHeight)
            GLES30.glUseProgram(finalProgram)
            GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
            bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, fboColorTex)
            bindTexture(GLES30.GL_TEXTURE7, GLES30.GL_TEXTURE_2D, aaTex)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "useAa"), 1f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "skipAcrylic"), 0f)
            drawFullscreenQuad()
            prevViewProj = unjitteredViewProj
        } else {
            // 关闭 / FXAA / SSAA：单次全屏 pass 直接合成到屏幕。
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, viewWidth, viewHeight)
            GLES30.glUseProgram(finalProgram)
            GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
            bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, fboColorTex)
            bindTexture(GLES30.GL_TEXTURE7, GLES30.GL_TEXTURE_2D, whiteTex)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "useAa"), 0f)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(finalProgram, "skipAcrylic"), 0f)
            drawFullscreenQuad()
            prevViewProj = null
            taaHistoryValid = false
        }
        if (prof) {
            tp = profileMark(4, tp)
            val now2 = System.nanoTime()
            if (profileLastFrameAt != 0L) profileFrameNs += now2 - profileLastFrameAt
            profileLastFrameAt = now2
            profileFrames++
            if (profileFrames >= 30) {
                profileFlush()
                profileLastFrameAt = 0L
            }
        }

        fpsFrames++
        val now = System.nanoTime()
        lastFrameAtNs = now
        if (now - fpsTimerNs >= 500_000_000L) {
            fpsValue = ((fpsFrames * 1_000_000_000.0) / (now - fpsTimerNs)).toInt()
            fpsFrames = 0
            fpsTimerNs = now
        }

        // 场景还在动就继续要下一帧；完全静止时不再请求，视图进入 0 FPS。
        // FPS 采样本身不触发任何请求。
        if (controller.needsFrame()) {
            requestRedraw()
        }
    }

    private fun uploadBitmapToGlTexture(existingTex: Int, bmp: Bitmap): Int {
        val texId = if (existingTex != 0) existingTex else IntArray(1).also {
            GLES30.glGenTextures(1, it, 0)
        }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return texId
    }

    private fun uploadPendingCoverIfAny() {
        if (clearCoversRequested) {
            clearCoversRequested = false
            pendingSongCovers.clear()
            pendingCoverBitmap = null
            if (activeCoverTex != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(activeCoverTex), 0)
                activeCoverTex = 0
            }
            if (coverTexBySong.isNotEmpty()) {
                val ids = coverTexBySong.values.toIntArray()
                GLES30.glDeleteTextures(ids.size, ids, 0)
                coverTexBySong.clear()
            }
            uploadedCoverRefs.clear()
            activeCoverRef = null
        }
        pendingCoverBitmap?.let { bmp ->
            pendingCoverBitmap = null
            // 同一张位图（宿主封面缓存命中）重复投递时不重传。
            if (!bmp.isRecycled && !(activeCoverTex != 0 && activeCoverRef?.get() === bmp)) {
                activeCoverTex = uploadBitmapToGlTexture(activeCoverTex, bmp)
                activeCoverRef = java.lang.ref.WeakReference(bmp)
            }
        }
        // 每帧只上传有限张：切换栏位时的封面洪峰摊到后面几帧，不让单帧卡住。
        var uploads = 0
        while (uploads < MAX_COVER_UPLOADS_PER_FRAME) {
            val pair = pendingSongCovers.poll() ?: break
            val (coverId, bmp) = pair
            if (bmp.isRecycled) continue
            if (coverTexBySong.containsKey(coverId) && uploadedCoverRefs[coverId]?.get() === bmp) continue
            val existing = coverTexBySong[coverId] ?: 0
            coverTexBySong[coverId] = uploadBitmapToGlTexture(existing, bmp)
            uploadedCoverRefs[coverId] = java.lang.ref.WeakReference(bmp)
            uploads++
        }
        if (pendingSongCovers.isNotEmpty()) requestRedraw()
    }

    /**
     * 消费 UI 线程投递的标签请求：修订号没变就跳过，否则重新生成位图并上传纹理。
     * 全部在 GL 线程做，避免 UI 线程被位图生成与纹理上传卡住。
     */
    private fun uploadPendingLabelsIfAny() {
        if (clearLabelsRequested) {
            clearLabelsRequested = false
            pendingLabels.clear()
            if (activeLabelTex != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(activeLabelTex), 0)
                activeLabelTex = 0
            }
            if (labelTexBySong.isNotEmpty()) {
                val ids = labelTexBySong.values.toIntArray()
                GLES30.glDeleteTextures(ids.size, ids, 0)
                labelTexBySong.clear()
            }
            activeLabelContent = null
            labelContentBySong.clear()
        }
        // 每帧只生成有限张标签：位图渲染 + 上传 + mip 链都不便宜，切换栏位时不能一帧全做完。
        var renders = 0
        while (renders < MAX_LABEL_UPLOADS_PER_FRAME) {
            val request = pendingLabels.poll() ?: break
            val content = LabelContent(request.coverId, request.title, request.artist, request.kind, request.id)
            if (request.coverId == ACTIVE_LABEL_ID) {
                val previous = activeLabelContent
                if (previous != null && previous.revision == content.revision && activeLabelTex != 0) continue
                activeLabelContent = content
                activeLabelTex = renderLabelTexture(activeLabelTex, content)
            } else {
                val previous = labelContentBySong[request.coverId]
                if (previous != null && previous.revision == content.revision && labelTexBySong.containsKey(request.coverId)) {
                    continue
                }
                labelContentBySong[request.coverId] = content
                val existing = labelTexBySong[request.coverId] ?: 0
                labelTexBySong[request.coverId] = renderLabelTexture(existing, content)
            }
            renders++
        }
        if (pendingLabels.isNotEmpty()) requestRedraw()
    }

    /**
     * 生成标签位图并上传成纹理（512×220，RGBA，带 mip 链）。
     * 失败时保留原纹理，画面不因此变花。
     */
    private fun renderLabelTexture(existingTex: Int, content: LabelContent): Int {
        return runCatching {
            val bitmap = LabelGlyphs.render(content.title, content.artist, content.kind, content.id)
            val scaled = Bitmap.createScaledBitmap(
                bitmap,
                LabelGlyphs.TEXTURE_WIDTH,
                LabelGlyphs.TEXTURE_HEIGHT,
                true,
            )
            if (scaled !== bitmap) bitmap.recycle()
            val texId = if (existingTex != 0) {
                existingTex
            } else {
                IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, scaled, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            scaled.recycle()
            texId
        }.getOrElse { error ->
            Log.w(TAG, "标签纹理生成失败", error)
            existingTex
        }
    }

    /**
     * 标签纹理的绑定规则（对应 Qt 的 prepare）：
     * 自己的标签优先；选中卡片可以回落到「当前曲目」的标签；
     * 其他卡片绝不借用别人的标签——没有就整块不画。
     */
    private fun labelTextureFor(actor: CardActorState): Int {
        if (actor.coverId >= 0) {
            val own = labelTexBySong[actor.coverId] ?: 0
            if (own != 0) return own
        }
        if (actor.isSelected) return activeLabelTex
        return 0
    }

    /**
     * GL 上下文重建后纹理句柄全部失效：清掉句柄，
     * 按已经登记过的内容重新入队，让标签在新的上下文里重画一遍。
     */
    private fun resetLabelTexturesForNewContext() {
        activeLabelTex = 0
        labelTexBySong.clear()
        pendingLabels.clear()
        labelContentBySong.values.forEach { content ->
            pendingLabels.add(LabelRequest(content.coverId, content.title, content.artist, content.kind, content.id))
        }
        activeLabelContent?.let { content ->
            pendingLabels.add(LabelRequest(ACTIVE_LABEL_ID, content.title, content.artist, content.kind, content.id))
        }
    }

    private fun drawFloor(snap: SceneFrameSnapshot) {
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_BACK)

        uploadSingleInstance(snap.floorModel, 0f, 0f, snap.theme, 0f)
        uploadSurface(
            r = snap.floorColor.x,
            g = snap.floorColor.y,
            b = snap.floorColor.z,
            a = 1f,
            roughness = 0.95f,
            type = 0f,
            floorFlag = 1f,
            darkR = snap.floorColor.x,
            darkG = snap.floorColor.y,
            darkB = snap.floorColor.z,
        )
        GLES30.glBindVertexArray(floorVao)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, 6, 1)
    }

    private fun drawRackInstances(loaded: BakedAssets, snap: SceneFrameSnapshot) {
        val count = snap.rackInstances.instanceCount
        if (count <= 0) return

        val requiredFloats = count * FLOATS_PER_INSTANCE
        if (rackInstanceBuffer.capacity() < requiredFloats) {
            rackInstanceBuffer =
                ByteBuffer.allocateDirect(max(requiredFloats, count * 2) * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
        }
        rackInstanceBuffer.clear()
        // 按到相机的距离从近到远提交实例：片元着色器很贵（3D 光场 + 法线图集），
        // 不排序时远处的卡片先画、近处的再把它整片盖掉，等于白算一遍。
        // 排序后靠深度测试的 early-z 直接丢弃被遮挡的片元。
        // 距离平方非负，直接用 float 位模式当高位键、实例序号当低位键，排序无需装箱。
        val matrices = snap.rackInstances.matrices
        val states = snap.rackInstances.states
        if (count > 1) {
            if (rackSortKeys.size < count) rackSortKeys = LongArray(max(count, rackSortKeys.size * 2))
            for (i in 0 until count) {
                val dx = matrices[i * 16 + 12] - snap.eye.x
                val dy = matrices[i * 16 + 13] - snap.eye.y
                val dz = matrices[i * 16 + 14] - snap.eye.z
                val distance = dx * dx + dy * dy + dz * dz
                rackSortKeys[i] = (java.lang.Float.floatToRawIntBits(distance).toLong() shl 32) or i.toLong()
            }
            java.util.Arrays.sort(rackSortKeys, 0, count)
            for (k in 0 until count) {
                val i = (rackSortKeys[k] and 0xFFFFFFFFL).toInt()
                rackInstanceBuffer.put(matrices, i * 16, 16)
                rackInstanceBuffer.put(states, i * 4, 4)
            }
        } else {
            for (i in 0 until count) {
                rackInstanceBuffer.put(matrices, i * 16, 16)
                rackInstanceBuffer.put(states, i * 4, 4)
            }
        }
        rackInstanceBuffer.flip()

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, cassetteInstanceVbo)
        GLES30.glBufferData(
            GLES30.GL_ARRAY_BUFFER,
            requiredFloats * 4,
            rackInstanceBuffer,
            GLES30.GL_DYNAMIC_DRAW,
        )

        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_BACK)

        GLES30.glBindVertexArray(cassetteVao)
        setupInstanceAttribs(cassetteInstanceVbo)

        if (rackProgram != 0) {
            // 精简变体只读 GlobalBlock 与三张烘焙图集：不需要逐部件上传材质，
            // 稳态下也没有 discard，前后排序的 early-z 可以完整生效。
            GLES30.glUseProgram(rackProgram)
            for (part in loaded.parts) {
                if (part.name !in RACK_SHELL_PARTS) continue
                GLES30.glDrawElementsInstanced(
                    GLES30.GL_TRIANGLES,
                    part.count,
                    GLES30.GL_UNSIGNED_INT,
                    part.start * 4,
                    count,
                )
            }
            // 地板与焦点列仍然用完整表面着色器。
            GLES30.glUseProgram(surfaceProgram)
            return
        }

        for (part in loaded.parts) {
            val type = when (part.name) {
                "Frosted_Polymer" -> 3f
                "Ivory_Edges" -> 4f
                "Optical_Diffuser" -> 5f
                else -> continue
            }
            val (cr, cg, cb) = when (part.name) {
                "Frosted_Polymer" -> lowFrostedColor
                "Ivory_Edges" -> lowIvoryColor
                else -> lowDiffuserColor
            }
            val dark = darkColors[part.name] ?: fallbackDarkColor
            uploadSurface(
                r = cr,
                g = cg,
                b = cb,
                a = 1f,
                roughness = if (part.name == "Frosted_Polymer") 0.28f else if (part.name == "Ivory_Edges") 0.38f else 0.70f,
                metalness = 0f,
                clearcoat = if (part.name == "Frosted_Polymer") 0.3f else 0f,
                clearcoatRoughness = if (part.name == "Frosted_Polymer") 0.25f else 0f,
                type = type,
                instancedFlag = 1f,
                darkR = dark.first,
                darkG = dark.second,
                darkB = dark.third,
            )
            GLES30.glDrawElementsInstanced(
                GLES30.GL_TRIANGLES,
                part.count,
                GLES30.GL_UNSIGNED_INT,
                part.start * 4,
                count,
            )
        }
    }

    private fun drawHeroActors(loaded: BakedAssets, snap: SceneFrameSnapshot) {
        if (snap.heroActors.isEmpty()) return

        // 1) 不透明内部部件（外壳背板、螺钉刻纹、CD 封面与银盘）
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)

        for (actor in snap.heroActors) {
            val focusedMode = if (snap.detail > 0.25f && actor.isSelected) 1f else 0f
            uploadSingleInstance(actor.model, actor.quality, actor.clarity, actor.theme, focusedMode)
            val heroFlag = if (actor.isSelected) 1f else 0f

            // Opaque cassette parts
            GLES30.glBindVertexArray(cassetteVao)
            setupInstanceAttribs(heroSingleInstanceVbo)
            for (part in loaded.parts) {
                if (part.name == "Frosted_Polymer" || part.name.startsWith("Optical_Film")) continue
                setCullForDoubleSided(true) // 焦点 & 邻壳保留双面内壁细节
                val (cr, cg, cb) = when (part.name) {
                    "Ivory_Edges" -> highIvoryColor
                    "Optical_Diffuser" -> highDiffuserColor
                    "Titanium_Fasteners" -> Triple(0.065f, 0.075f, 0.08f)
                    else -> Triple(part.colorR, part.colorG, part.colorB)
                }
                val type = when (part.name) {
                    "Ivory_Edges" -> 4f
                    "Optical_Diffuser" -> 5f
                    else -> 2f
                }
                val dark = darkColors[part.name] ?: fallbackDarkColor
                uploadSurface(
                    r = cr,
                    g = cg,
                    b = cb,
                    a = 1f,
                    roughness = if (part.name == "Ivory_Edges") 0.31f else if (part.name == "Optical_Diffuser") 0.7f else part.roughness,
                    metalness = part.metalness,
                    indexInlay = if (part.name == "Index_Inlay") 1f else 0f,
                    type = type,
                    side = 2f,
                    darkR = dark.first,
                    darkG = dark.second,
                    darkB = dark.third,
                    heroFlag = heroFlag,
                )
                GLES30.glDrawElementsInstanced(
                    GLES30.GL_TRIANGLES,
                    part.count,
                    GLES30.GL_UNSIGNED_INT,
                    part.start * 4,
                    1,
                )
            }

            // Disc print & silver body
            val cachedSongTex = if (actor.coverId >= 0) coverTexBySong[actor.coverId] ?: 0 else 0
            val coverTexToUse = when {
                cachedSongTex != 0 -> cachedSongTex
                actor.isSelected && activeCoverTex != 0 -> activeCoverTex
                else -> placeholderCoverTex
            }
            bindTexture(GLES30.GL_TEXTURE5, GLES30.GL_TEXTURE_2D, coverTexToUse)
            setCullForDoubleSided(true)

            uploadSurface(
                r = 1f, g = 1f, b = 1f, a = 1f,
                roughness = 0.36f, metalness = 0f,
                clearcoat = 0.12f, clearcoatRoughness = 0.25f,
                cosDisc = cos(actor.discAngle), sinDisc = sin(actor.discAngle),
                type = 6f, side = 2f, heroFlag = heroFlag,
            )
            GLES30.glBindVertexArray(discPrintVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, discPrintCount, 1)

            uploadSurface(
                r = 0.68f, g = 0.72f, b = 0.74f, a = 1f,
                roughness = 0.22f, metalness = 0.82f,
                clearcoat = 0.12f, clearcoatRoughness = 0.25f,
                type = 8f, side = 2f, heroFlag = heroFlag,
            )
            GLES30.glBindVertexArray(discBodyVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, discBodyCount, 1)
        }

        // 2) 半透明部件（轴心透明环、光学薄膜、Frosted_Polymer 玻璃前盖）
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFuncSeparate(
            GLES30.GL_SRC_ALPHA,
            GLES30.GL_ONE_MINUS_SRC_ALPHA,
            GLES30.GL_ONE,
            GLES30.GL_ONE_MINUS_SRC_ALPHA,
        )
        setCullForDoubleSided(true)

        for (actor in snap.heroActors) {
            val focusedMode = if (snap.detail > 0.25f && actor.isSelected) 1f else 0f
            uploadSingleInstance(actor.model, actor.quality, actor.clarity, actor.theme, focusedMode)
            val heroFlag = if (actor.isSelected) 1f else 0f

            // Hub
            uploadSurface(
                r = 0.96f, g = 0.97f, b = 0.96f, a = 1f,
                roughness = 0.13f, metalness = 0f, transmission = 0.65f, thickness = 0.02f,
                clearcoat = 0.12f, clearcoatRoughness = 0.25f,
                type = 8f, side = 2f, heroFlag = heroFlag,
            )
            GLES30.glBindVertexArray(discHubVao)
            GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, discHubCount, 1)

            // Optical_Film & Frosted_Polymer
            GLES30.glBindVertexArray(cassetteVao)
            setupInstanceAttribs(heroSingleInstanceVbo)
            val frostedAlpha = 0.62f + (0.20f - 0.62f) * snap.detail
            for (part in loaded.parts) {
                if (part.name != "Frosted_Polymer" && !part.name.startsWith("Optical_Film")) continue
                val dark = darkColors[part.name] ?: fallbackDarkColor
                val isFilm = part.name.startsWith("Optical_Film")
                uploadSurface(
                    r = if (isFilm) part.colorR else highFrostedColor.first,
                    g = if (isFilm) part.colorG else highFrostedColor.second,
                    b = if (isFilm) part.colorB else highFrostedColor.third,
                    a = if (isFilm) 0.35f else frostedAlpha,
                    roughness = if (isFilm) part.roughness else 0.21f,
                    metalness = part.metalness,
                    type = 3f,
                    side = 2f,
                    darkR = dark.first,
                    darkG = dark.second,
                    darkB = dark.third,
                    heroFlag = heroFlag,
                )
                GLES30.glDrawElementsInstanced(
                    GLES30.GL_TRIANGLES,
                    part.count,
                    GLES30.GL_UNSIGNED_INT,
                    part.start * 4,
                    1,
                )
            }

            // 曲目标签（贴纸）：盒子正面左上角那块 0.8 × 0.22 的纸面。
            // 放在光学薄膜 / 磨砂前盖之后画，和 Qt 里 label 的绘制顺序一致。
            // 没有标签纹理的卡片整块跳过：暗色主题下白色占位会被反相成一块空白深色板。
            val labelTex = labelTextureFor(actor)
            if (labelTex != 0) {
                bindTexture(GLES30.GL_TEXTURE4, GLES30.GL_TEXTURE_2D, labelTex)
                uploadSurface(
                    r = 1f, g = 1f, b = 1f, a = 1f,
                    roughness = 1f, metalness = 0f,
                    type = 1f, side = 2f, heroFlag = heroFlag,
                )
                GLES30.glBindVertexArray(labelPlaneVao)
                GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, labelPlaneCount, 1)
                // 纹理单元 4 还原成白占位，别让后面的部件误采到标签纹理。
                bindTexture(GLES30.GL_TEXTURE4, GLES30.GL_TEXTURE_2D, whiteTex)
            }
        }
        GLES30.glDepthMask(true)
    }

    private fun setCullForDoubleSided(doubleSided: Boolean) {
        if (doubleSided) {
            GLES30.glDisable(GLES30.GL_CULL_FACE)
        } else {
            GLES30.glEnable(GLES30.GL_CULL_FACE)
            GLES30.glCullFace(GLES30.GL_BACK)
        }
    }

    private fun uploadGlobals(snap: SceneFrameSnapshot, projection: Mat4) {
        val projInv = projection.inverse()
        val aoInv = snap.aoProjection.inverse()
        val id = Mat4.identity()

        var i = 0
        fun putMat(mat: Mat4) {
            System.arraycopy(mat.m, 0, globalFloats, i, 16)
            i += 16
        }
        fun putVec(x: Float, y: Float, z: Float, w: Float) {
            globalFloats[i++] = x
            globalFloats[i++] = y
            globalFloats[i++] = z
            globalFloats[i++] = w
        }

        putMat(snap.view)
        putMat(projection)
        putMat(id)
        putMat(projInv)
        putMat(snap.aoProjection)
        putMat(aoInv)
        putVec(snap.eye.x, snap.eye.y, snap.eye.z, 0f)
        putVec(snap.fogColor.x, snap.fogColor.y, snap.fogColor.z, 0f)
        putVec(snap.fogNear, snap.fogFar, 0f, 0f)
        putVec(viewWidth.toFloat(), viewHeight.toFloat(), snap.theme, 0f)
        putVec(5f, 300f, snap.detail, 0f)
        putMat(id) // correction (OpenGL native NDC)
        // backend.x = 1.0 (FBO is Y-up), songPanelTop 动态随 detail 进度插值, transition=0.14, mobileHud=1.0
        putVec(1f, snap.songPanelTop, 0.14f, 1f)
        putMat(snap.emitterWorld)
        putMat(snap.emitterInverse)
        putVec(snap.lightPower, 1f, 0.62f, 0f)
        putVec(1f, 0.72f, 0.38f, 1f)
        val fxaaFlag = if (aaMode == AaMode.FXAA) 1f else 0f
        putVec(if (assets?.normalRgba8 == true) 1f else 0f, fxaaFlag, archiveMaskAlpha, 0f)

        globalBuffer.clear()
        globalBuffer.put(globalFloats)
        globalBuffer.flip()
        GLES30.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, globalUbo)
        GLES30.glBufferSubData(GLES30.GL_UNIFORM_BUFFER, 0, 180 * 4, globalBuffer)
    }

    private fun uploadSingleInstance(model: Mat4, quality: Float, clarity: Float, theme: Float, mode: Float) {
        System.arraycopy(model.m, 0, singleInstanceFloats, 0, 16)
        singleInstanceFloats[16] = quality
        singleInstanceFloats[17] = clarity
        singleInstanceFloats[18] = theme
        singleInstanceFloats[19] = mode
        singleInstanceBuffer.clear()
        singleInstanceBuffer.put(singleInstanceFloats)
        singleInstanceBuffer.flip()
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, heroSingleInstanceVbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, INSTANCE_STRIDE_BYTES, singleInstanceBuffer)
    }

    private fun uploadSurface(
        r: Float,
        g: Float,
        b: Float,
        a: Float,
        roughness: Float = 0.5f,
        metalness: Float = 0f,
        transmission: Float = 0f,
        thickness: Float = 0f,
        ior: Float = 1.46f,
        attenuationDist: Float = 2f,
        indexInlay: Float = 0f,
        clearcoat: Float = 0f,
        clearcoatRoughness: Float = 0f,
        cosDisc: Float = 1f,
        sinDisc: Float = 0f,
        type: Float = 0f,
        side: Float = 0f,
        floorFlag: Float = 0f,
        darkR: Float = 0.5f,
        darkG: Float = 0.5f,
        darkB: Float = 0.5f,
        instancedFlag: Float = 0f,
        heroFlag: Float = 0f,
    ) {
        surfaceFloats[0] = r; surfaceFloats[1] = g; surfaceFloats[2] = b; surfaceFloats[3] = a
        surfaceFloats[4] = roughness; surfaceFloats[5] = metalness; surfaceFloats[6] = transmission; surfaceFloats[7] = thickness
        surfaceFloats[8] = ior; surfaceFloats[9] = attenuationDist; surfaceFloats[10] = indexInlay; surfaceFloats[11] = 0f
        surfaceFloats[12] = 1f; surfaceFloats[13] = 1f; surfaceFloats[14] = 1f; surfaceFloats[15] = 0f
        surfaceFloats[16] = clearcoat; surfaceFloats[17] = clearcoatRoughness; surfaceFloats[18] = cosDisc; surfaceFloats[19] = sinDisc
        surfaceFloats[20] = type; surfaceFloats[21] = side; surfaceFloats[22] = 0f; surfaceFloats[23] = floorFlag
        surfaceFloats[24] = darkR; surfaceFloats[25] = darkG; surfaceFloats[26] = darkB; surfaceFloats[27] = instancedFlag
        surfaceFloats[28] = heroFlag; surfaceFloats[29] = 0f; surfaceFloats[30] = 0f; surfaceFloats[31] = 0f

        surfaceBuffer.clear()
        surfaceBuffer.put(surfaceFloats)
        surfaceBuffer.flip()
        GLES30.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, surfaceUbo)
        GLES30.glBufferSubData(GLES30.GL_UNIFORM_BUFFER, 0, 32 * 4, surfaceBuffer)
    }

    private fun bindUniformAndSamplers() {
        GLES30.glUseProgram(surfaceProgram)
        val gIdx = GLES30.glGetUniformBlockIndex(surfaceProgram, "GlobalBlock")
        if (gIdx >= 0) GLES30.glUniformBlockBinding(surfaceProgram, gIdx, 0)
        val sIdx = GLES30.glGetUniformBlockIndex(surfaceProgram, "SurfaceBlock")
        if (sIdx >= 0) GLES30.glUniformBlockBinding(surfaceProgram, sIdx, 1)

        GLES30.glUniform1i(GLES30.glGetUniformLocation(surfaceProgram, "surfaceAtlas"), 2)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(surfaceProgram, "lightAtlas"), 3)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(surfaceProgram, "label"), 4)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(surfaceProgram, "cover"), 5)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(surfaceProgram, "normalAtlas"), 6)

        GLES30.glUseProgram(finalProgram)
        val fgIdx = GLES30.glGetUniformBlockIndex(finalProgram, "GlobalBlock")
        if (fgIdx >= 0) GLES30.glUniformBlockBinding(finalProgram, fgIdx, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProgram, "sceneColor"), 2)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(finalProgram, "aaColor"), 7)

        if (rackProgram != 0) {
            GLES30.glUseProgram(rackProgram)
            val rgIdx = GLES30.glGetUniformBlockIndex(rackProgram, "GlobalBlock")
            if (rgIdx >= 0) GLES30.glUniformBlockBinding(rackProgram, rgIdx, 0)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rackProgram, "surfaceAtlas"), 2)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rackProgram, "lightAtlas"), 3)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(rackProgram, "normalAtlas"), 6)
        }
    }

    private fun createBuffersAndGeometry(loaded: BakedAssets) {
        val ubos = IntArray(2)
        GLES30.glGenBuffers(2, ubos, 0)
        globalUbo = ubos[0]
        surfaceUbo = ubos[1]
        GLES30.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, globalUbo)
        GLES30.glBufferData(GLES30.GL_UNIFORM_BUFFER, 180 * 4, null, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, surfaceUbo)
        GLES30.glBufferData(GLES30.GL_UNIFORM_BUFFER, 32 * 4, null, GLES30.GL_DYNAMIC_DRAW)

        val instBufs = IntArray(2)
        GLES30.glGenBuffers(2, instBufs, 0)
        cassetteInstanceVbo = instBufs[0]
        heroSingleInstanceVbo = instBufs[1]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, heroSingleInstanceVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, INSTANCE_STRIDE_BYTES, null, GLES30.GL_DYNAMIC_DRAW)

        // Cassette VAO
        val cIds = IntArray(3)
        GLES30.glGenVertexArrays(1, cIds, 0)
        cassetteVao = cIds[0]
        GLES30.glGenBuffers(2, cIds, 1)
        cassetteVbo = cIds[1]
        cassetteEbo = cIds[2]
        GLES30.glBindVertexArray(cassetteVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, cassetteVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, loaded.vertices.remaining(), loaded.vertices, GLES30.GL_STATIC_DRAW)
        setupVertexAttribs()
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, cassetteEbo)
        GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, loaded.indices.remaining(), loaded.indices, GLES30.GL_STATIC_DRAW)
        GLES30.glBindVertexArray(0)

        fun createStaticMeshVao(mesh: DiscGeometry.Mesh): Triple<Int, Int, Int> {
            val ids = IntArray(2)
            GLES30.glGenVertexArrays(1, ids, 0)
            GLES30.glGenBuffers(1, ids, 1)
            val fb = ByteBuffer.allocateDirect(mesh.vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            fb.put(mesh.vertices).flip()
            GLES30.glBindVertexArray(ids[0])
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[1])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, mesh.vertices.size * 4, fb, GLES30.GL_STATIC_DRAW)
            setupVertexAttribs()
            setupInstanceAttribs(heroSingleInstanceVbo)
            GLES30.glBindVertexArray(0)
            return Triple(ids[0], ids[1], mesh.vertexCount)
        }

        val (fVao, fVbo, _) = createStaticMeshVao(DiscGeometry.plane(-100f, -100f, 100f, 100f, 0f))
        floorVao = fVao; floorVbo = fVbo

        val printMesh = DiscGeometry.annulus(DiscGeometry.HUB_RADIUS, DiscGeometry.PRINT_RADIUS, 0.105f, 0.105f, solid = false)
        val (pVao, pVbo, pCnt) = createStaticMeshVao(printMesh)
        discPrintVao = pVao; discPrintVbo = pVbo; discPrintCount = pCnt

        val bodyMesh = DiscGeometry.annulus(DiscGeometry.HOLE_RADIUS, DiscGeometry.RADIUS, 0.10f, 0.055f, solid = true)
        val (bVao, bVbo, bCnt) = createStaticMeshVao(bodyMesh)
        discBodyVao = bVao; discBodyVbo = bVbo; discBodyCount = bCnt

        val hubMesh = DiscGeometry.annulus(DiscGeometry.HOLE_RADIUS, DiscGeometry.HUB_RADIUS, 0.112f, 0.055f, solid = true)
        val (hVao, hVbo, hCnt) = createStaticMeshVao(hubMesh)
        discHubVao = hVao; discHubVbo = hVbo; discHubCount = hCnt

        // CD 盒正面的曲目标签（贴纸）：与封面圆盘一样，单实例 + 独立 VAO，自带 UV。
        val (lVao, lVbo, lCnt) = createStaticMeshVao(DiscGeometry.musicLabelPlane())
        labelPlaneVao = lVao; labelPlaneVbo = lVbo; labelPlaneCount = lCnt
    }

    private fun setupVertexAttribs() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 12)
        GLES30.glEnableVertexAttribArray(2)
        GLES30.glVertexAttribPointer(2, 2, GLES30.GL_FLOAT, false, VERTEX_STRIDE_BYTES, 24)
    }

    private fun setupInstanceAttribs(vbo: Int) {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        for (slot in 0 until 5) {
            val loc = 3 + slot
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, 4, GLES30.GL_FLOAT, false, INSTANCE_STRIDE_BYTES, slot * 16)
            GLES30.glVertexAttribDivisor(loc, 1)
        }
    }

    private fun createBakedTextures(loaded: BakedAssets) {
        val textures = IntArray(5)
        GLES30.glGenTextures(5, textures, 0)
        surfaceAtlasTex = textures[0]
        lightAtlasTex = textures[1]
        normalAtlasTex = textures[2]
        whiteTex = textures[3]
        placeholderCoverTex = textures[4]

        // 1. Surface Atlas (1024 -> 1, 11 levels)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, surfaceAtlasTex)
        loaded.surfaceAtlasMipBytes.forEachIndexed { level, (dim, bytes) ->
            val buf = ByteBuffer.allocateDirect(bytes.size).put(bytes)
            buf.position(0)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, level, GLES30.GL_RGBA8, dim, dim, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        }
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_BASE_LEVEL, 0)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAX_LEVEL, loaded.surfaceAtlasMipBytes.size - 1)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 2. 3D Light Volume
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lightAtlasTex)
        val lightBuf = ByteBuffer.allocateDirect(loaded.lightBytes.size).put(loaded.lightBytes)
        lightBuf.position(0)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA8,
            loaded.lightFieldSize * 6,
            loaded.lightFieldSize,
            24,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            lightBuf,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        // 3. Normal Atlas
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, normalAtlasTex)
        val normBuf = ByteBuffer.allocateDirect(loaded.normalBytes.size).put(loaded.normalBytes)
        normBuf.position(0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 128, 256, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, normBuf)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 4. White fallback
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, whiteTex)
        val wBuf = ByteBuffer.allocateDirect(4).put(byteArrayOf(-1, -1, -1, -1))
        wBuf.position(0)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, wBuf)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 5. Placeholder Rhine Lab Disc Print Cover
        val placeholderBmp = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(placeholderBmp)
        canvas.drawColor(Color.rgb(42, 50, 52))
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(140, 212, 165, 92)
        }
        canvas.drawCircle(256f, 256f, 198f, ringPaint)
        canvas.drawCircle(256f, 256f, 148f, Paint(ringPaint).apply { color = Color.argb(80, 224, 220, 210) })
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(228, 222, 208)
            textSize = 36f
            letterSpacing = 0.15f
        }
        canvas.drawText("RHINE LAB", 142f, 170f, textPaint)
        canvas.drawText("KT ARCHIVE", 140f, 366f, Paint(textPaint).apply { color = Color.rgb(212, 165, 92); textSize = 26f })

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, placeholderCoverTex)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, placeholderBmp, 0)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        placeholderBmp.recycle()
    }

    private fun rebuildHdrFbo(w: Int, h: Int) {
        if (fboId != 0 && fboWidth == w && fboHeight == h) return
        if (fboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
            GLES30.glDeleteTextures(1, intArrayOf(fboColorTex), 0)
            GLES30.glDeleteRenderbuffers(1, intArrayOf(fboDepthRb), 0)
        }
        fboWidth = w
        fboHeight = h
        // 渲染尺寸变了，历史帧与上一帧矩阵都失效。
        taaHistoryValid = false
        prevViewProj = null

        val fb = IntArray(1); GLES30.glGenFramebuffers(1, fb, 0); fboId = fb[0]
        val tex = IntArray(1); GLES30.glGenTextures(1, tex, 0); fboColorTex = tex[0]
        val rb = IntArray(1); GLES30.glGenRenderbuffers(1, rb, 0); fboDepthRb = rb[0]

        GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, fboDepthRb)
        GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, w, h)

        fun attachColor(internalFormat: Int, type: Int): Boolean {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboColorTex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, GLES30.GL_RGBA, type, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId)
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, fboColorTex, 0)
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, fboDepthRb)
            return GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        }

        if (!attachColor(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT)) {
            Log.w(TAG, "RGBA16F FBO incomplete; falling back to RGBA8")
            check(attachColor(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE)) { "FBO setup failed" }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun bindTexture(unit: Int, target: Int, texId: Int) {
        GLES30.glActiveTexture(unit)
        GLES30.glBindTexture(target, texId)
    }

    private fun drawFullscreenQuad() {
        GLES30.glBindVertexArray(quadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
    }

    /**
     * 剖析打点：先取「本段 GL 调用提交完」的时刻，再 glFinish 等 GPU 跑完，
     * 两者之差就是 GPU 段耗时；返回新的时间基准。调用前的时间基准由上一段返回。
     */
    private fun profileMark(index: Int, previous: Long): Long {
        val submitted = System.nanoTime()
        GLES30.glFinish()
        val finished = System.nanoTime()
        profileSubmitNs[index] += submitted - previous
        profileFinishNs[index] += finished - submitted
        return finished
    }

    private fun profileFlush() {
        val frames = profileFrames
        if (frames <= 0) return
        val summary = buildString {
            append("profile ")
            append(fboWidth).append('x').append(fboHeight)
            append(" aa=").append(aaMode.label)
            append(" frame=").append(String.format("%.1f", profileFrameNs / 1_000_000.0 / frames)).append("ms")
            var cpuTotal = 0L
            var gpuTotal = 0L
            for (i in profileNames.indices) {
                val cpu = profileSubmitNs[i] / 1_000_000.0 / frames
                val gpu = profileFinishNs[i] / 1_000_000.0 / frames
                cpuTotal += profileSubmitNs[i]
                gpuTotal += profileFinishNs[i]
                append(" | ").append(profileNames[i])
                append(" cpu=").append(String.format("%.2f", cpu))
                append(" gpu=").append(String.format("%.2f", gpu))
            }
            append(" | cpuTotal=").append(String.format("%.2f", cpuTotal / 1_000_000.0 / frames))
            append(" gpuTotal=").append(String.format("%.2f", gpuTotal / 1_000_000.0 / frames))
        }
        lastProfileSummary = summary
        Log.i(TAG, summary)
        for (i in profileNames.indices) {
            profileSubmitNs[i] = 0
            profileFinishNs[i] = 0
        }
        profileFrames = 0
        profileFrameNs = 0L
    }

    /** Halton(2,3) 低差异序列：8 个相位平移到 [-0.5, 0.5) 像素（与 Engine::haltonJitter 一致）。 */
    private fun halton(index: Int, base: Int): Float {
        var fraction = 1f
        var result = 0f
        var i = index
        while (i > 0) {
            fraction /= base
            result += fraction * (i % base)
            i /= base
        }
        return result
    }

    private fun nextJitter(): Pair<Float, Float> {
        val index = (jitterPhase % 8) + 1
        jitterPhase = (jitterPhase + 1) % 8
        return (halton(index, 2) - 0.5f) to (halton(index, 3) - 0.5f)
    }

    /** 与 RhineRender::applyJitter 一致：投影矩阵第 3 列加亚像素偏移。 */
    private fun applyJitter(projection: Mat4, jx: Float, jy: Float): Mat4 {
        val m = projection.m.copyOf()
        m[8] -= 2f * jx / max(1, fboWidth)
        m[9] += 2f * jy / max(1, fboHeight)
        return Mat4(m)
    }

    private fun ensureColorTarget(target: ColorTarget, w: Int, h: Int) {
        if (target.fbo != 0 && target.width == w && target.height == h) return
        deleteColorTarget(target)
        target.width = w
        target.height = h
        val fb = IntArray(1)
        GLES30.glGenFramebuffers(1, fb, 0)
        target.fbo = fb[0]
        val tx = IntArray(1)
        GLES30.glGenTextures(1, tx, 0)
        target.tex = tx[0]

        fun attach(internalFormat: Int, type: Int): Boolean {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target.tex)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, GLES30.GL_RGBA, type, null)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D,
                target.tex,
                0,
            )
            return GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE
        }

        if (!attach(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT)) {
            Log.w(TAG, "RGBA16F 目标不完整，回退 RGBA8 (${w}x$h)")
            check(attach(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE)) { "离屏颜色目标创建失败" }
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun deleteColorTarget(target: ColorTarget) {
        if (target.fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
        if (target.tex != 0) GLES30.glDeleteTextures(1, intArrayOf(target.tex), 0)
        target.fbo = 0
        target.tex = 0
        target.width = 0
        target.height = 0
    }

    private fun ensureDepthCopyTarget(w: Int, h: Int) {
        if (depthCopyFbo != 0 && depthCopyWidth == w && depthCopyHeight == h) return
        if (depthCopyFbo != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(depthCopyFbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(depthCopyTex), 0)
        }
        depthCopyWidth = w
        depthCopyHeight = h
        val fb = IntArray(1)
        GLES30.glGenFramebuffers(1, fb, 0)
        depthCopyFbo = fb[0]
        val tx = IntArray(1)
        GLES30.glGenTextures(1, tx, 0)
        depthCopyTex = tx[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthCopyTex)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_DEPTH_COMPONENT24,
            w,
            h,
            0,
            GLES30.GL_DEPTH_COMPONENT,
            GLES30.GL_UNSIGNED_INT,
            null,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_MODE, GLES30.GL_NONE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, depthCopyFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_DEPTH_ATTACHMENT,
            GLES30.GL_TEXTURE_2D,
            depthCopyTex,
            0,
        )
        // 只有深度附件的 FBO：显式关掉颜色读写，否则部分驱动判定不完整。
        GLES30.glDrawBuffers(1, intArrayOf(GLES30.GL_NONE), 0)
        GLES30.glReadBuffer(GLES30.GL_NONE)
        if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.w(TAG, "深度拷贝 FBO 不完整，TAA 将退化为无历史")
            GLES30.glDeleteFramebuffers(1, intArrayOf(depthCopyFbo), 0)
            GLES30.glDeleteTextures(1, intArrayOf(depthCopyTex), 0)
            depthCopyFbo = 0
            depthCopyTex = 0
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * TAA 解析：当前帧 LDR + 上一帧历史 → 新历史，返回新历史的纹理。
     * 历史按相机运动重投影（深度 + 上一帧 viewProj），再用当前帧 3×3 邻域夹紧。
     */
    private fun resolveTaa(unjitteredViewProj: Mat4): Int {
        taaHistory.forEach { ensureColorTarget(it, fboWidth, fboHeight) }
        val previous = prevViewProj
        val valid = taaHistoryValid && previous != null && depthCopyFbo != 0

        if (depthCopyFbo != 0) {
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fboId)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, depthCopyFbo)
            GLES30.glBlitFramebuffer(
                0, 0, fboWidth, fboHeight,
                0, 0, fboWidth, fboHeight,
                GLES30.GL_DEPTH_BUFFER_BIT,
                GLES30.GL_NEAREST,
            )
        }

        val next = 1 - taaIndex
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, taaHistory[next].fbo)
        GLES30.glViewport(0, 0, fboWidth, fboHeight)
        GLES30.glUseProgram(taaProgram)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
        bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, ldrTarget.tex)
        bindTexture(GLES30.GL_TEXTURE3, GLES30.GL_TEXTURE_2D, taaHistory[taaIndex].tex)
        bindTexture(GLES30.GL_TEXTURE4, GLES30.GL_TEXTURE_2D, if (depthCopyTex != 0) depthCopyTex else whiteTex)
        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(taaProgram, "uCurInvViewProj"),
            1,
            false,
            unjitteredViewProj.inverse().m,
            0,
        )
        GLES30.glUniformMatrix4fv(
            GLES30.glGetUniformLocation(taaProgram, "uPrevViewProj"),
            1,
            false,
            (previous ?: unjitteredViewProj).m,
            0,
        )
        GLES30.glUniform1f(GLES30.glGetUniformLocation(taaProgram, "uHistoryValid"), if (valid) 1f else 0f)
        drawFullscreenQuad()

        taaIndex = next
        taaHistoryValid = true
        return taaHistory[next].tex
    }

    /**
     * FSR1：EASU 把渲染分辨率放大到显示分辨率，RCAS 做对比度自适应锐化。
     * 返回 RCAS 输出纹理。锐度按 FsrSharpness.h 的规则随放大倍数衰减。
     */
    private fun resolveFsr(): Int {
        ensureColorTarget(fsrTargets[0], viewWidth, viewHeight)
        ensureColorTarget(fsrTargets[1], viewWidth, viewHeight)
        val iw = max(1, fboWidth).toFloat()
        val ih = max(1, fboHeight).toFloat()
        val ow = max(1, viewWidth).toFloat()
        val oh = max(1, viewHeight).toFloat()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fsrTargets[0].fbo)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glUseProgram(easuProgram)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
        bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, ldrTarget.tex)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(easuProgram, "uCon0"),
            iw / ow,
            ih / oh,
            0.5f * iw / ow - 0.5f,
            0.5f * ih / oh - 0.5f,
        )
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(easuProgram, "uCon1"),
            1f / iw,
            1f / ih,
            1f / iw,
            -1f / ih,
        )
        drawFullscreenQuad()

        // 锐化档位：设置百分比 → 档（0 = 最锐），再按 1/√放大倍数 衰减。
        val ratio = ow / iw
        val scale = if (ratio <= 1f) 1f else (1f / sqrt(ratio)).coerceIn(0.25f, 1f)
        val effective = fsrSharpnessPercent.coerceIn(0, 100) * scale
        val stops = (100f - effective) / 100f * 2f

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fsrTargets[1].fbo)
        GLES30.glUseProgram(rcasProgram)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, globalUbo)
        bindTexture(GLES30.GL_TEXTURE2, GLES30.GL_TEXTURE_2D, fsrTargets[0].tex)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(rcasProgram, "uCon0"), 2f.pow(-stops), 0f, 0f, 0f)
        drawFullscreenQuad()
        return fsrTargets[1].tex
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            error("Shader compile failed ($type): $log")
        }
        return shader
    }

    private fun createProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            error("Program link failed: $log")
        }
        return prog
    }
}
