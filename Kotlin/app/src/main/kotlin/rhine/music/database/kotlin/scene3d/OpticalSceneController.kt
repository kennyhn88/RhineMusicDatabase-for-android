package rhine.music.database.kotlin.scene3d

import rhine.music.database.kotlin.protocol.CdDetailScope
import rhine.music.database.kotlin.ui.BootTimeline
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class CellCoord(val lane: Int, val row: Int)

data class CardActorState(
    val cell: CellCoord,
    val model: Mat4,
    val quality: Float,
    val clarity: Float,
    val theme: Float,
    val isSelected: Boolean,
    val isNeighborDetail: Boolean,
    val discAngle: Float,
    /** 封面纹理键：栏 id × 10000 + 栏内曲目序号，跨栏不冲突。 */
    val coverId: Int,
    val trackIndex: Int,
    /** 归位卡片：换格后旧主体落回架位的过渡副本。 */
    val isReturning: Boolean = false,
)

data class RackInstanceData(
    val matrices: FloatArray,
    val states: FloatArray,
    val instanceCount: Int,
)

data class SceneFrameSnapshot(
    val view: Mat4,
    val projection: Mat4,
    val aoProjection: Mat4,
    val eye: Vec3,
    val fogColor: Vec3,
    val backgroundColor: Vec3,
    val fogNear: Float,
    val fogFar: Float,
    val theme: Float,
    val detail: Float,
    val songPanelTop: Float,
    val emitterWorld: Mat4,
    val emitterInverse: Mat4,
    val lightPower: Float,
    val floorModel: Mat4,
    val floorColor: Vec3,
    val rackInstances: RackInstanceData,
    val heroActors: List<CardActorState>,
)

/** 一栏对应一个歌单：key 稳定标识歌单，trackCount 为栏内曲目数。 */
data class SceneColumnSpec(val key: String, val title: String, val trackCount: Int)

/**
 * 纯 Kotlin 3D 光学 CD 架控制器。
 *
 * 动画与交互按原项目实现移植：
 *  - SceneMotion：临界阻尼弹簧 Spring::damp、ArchiveField::sample（扫描波 / 落位波 / 呼吸 / 选中脉冲涟漪）、
 *    入场 entryZ = -28·(1-reveal)、ThemeWave 逐格续接、Decryption 解密清晰度
 *  - SceneDrag：双轴逆投影拖拽、摩擦 2.4 的惯性滑行、弹簧 10 的格位吸附
 *  - NativeSceneUpdate / NativeSceneCamera / NativeSceneInput / SceneLifetimePolicy：
 *    抬升 / 轨道 / 肩部 / 栏焦点弹簧、归位卡片、所在栏抬起、详情态旋转与镜头
 *
 * 布局约定：每一栏是一个歌单；栏方向按栏数循环，行方向按曲目数循环，坐标不设上下限，
 * 因此可以自由拖动任意距离。切歌单时选中 CD 移到新歌单所在的栏，旧歌单仍留在原栏可横向拖回。
 */
class OpticalSceneController {
    companion object {
        /** 每栏起始行（与原项目 ArchiveColumn::firstRow 一致）。 */
        const val FIRST_ROW = 12
        const val LANE_PITCH = 5.2f
        const val ROW_PITCH = 0.62f

        /** 「全视野」精模窗口：左侧 4 张、右侧 10 张。 */
        const val HERO_MIN = -4
        const val HERO_MAX = 10

        private const val PREVIEW_LIFT = 0.70
        private const val DETAIL_LIFT = 4.05
        private const val LANE_LIFT = 0.28
        private const val RETURNED_LIFT = 0.05
        private const val RATE_BLEND = 2.8
        private const val RATE_REDUCED = 35.0
        private const val RATE_CAMERA = 3.7
        private const val RATE_SHOULDER = 5.0
        private const val RATE_LANE_FOCUS = 4.0
        private const val RATE_LIFT = 4.2
        private const val RATE_EYE = 5.0
        private const val RATE_LANE_LIFT = 12.0
        private const val RATE_RETURN_LIFT = 4.5
        private const val RATE_RETURN_ANGLE = 7.0
        private const val RATE_IDLE_ON = 0.8
        private const val RATE_IDLE_OFF = 4.0
        private const val RATE_PULSE_GAIN = 8.0
        private const val RATE_SNAP = 10.0
        private const val RATE_CLARITY_DECAY = 9.0
        private const val FRICTION = 2.4
        private const val COAST_MIN_VELOCITY = 0.75
        private const val COAST_END_VELOCITY = 0.6
        private const val IDLE_DELAY_SECONDS = 2.5
        private const val ENTRY_DEPTH = 28.0
        private const val CONVERGED = 0.0001
        private const val SETTLED_LIFT = 0.01

        /** 扫描波衰减到该值以下即可视为「看不见了」（exp(-3t)，约 2.3 秒）。 */
        private const val SCAN_BLEND_EPS = 0.002

        /** 脉冲增益收敛阈值（它乘在涟漪上，1e-3 远低于一个像素）。 */
        private const val PULSE_GAIN_EPS = 0.001

        /** 详情过渡（detail）收敛阈值。 */
        private const val DETAIL_EPS = 0.0005

        /** 相机眼位 / 注视点的收敛误差上限（世界单位）：只作兜底，真正判据是位移。 */
        private const val CAMERA_EPS = 0.05

        /** 相机每帧位移的收敛阈值（世界单位 / 度）：位移小于它即视为已经收敛到位。 */
        private const val CAMERA_MOVE_EPS = 2e-5
        private const val PULSE_LIFE = 3.2
        private const val MAX_PULSES = 6
        private const val MAX_RETURNING = 48
        private const val MAX_NAVIGATE_STEPS = 64
        private const val TAP_SLOP_PX = 7f
        private const val DRAG_START_PX = 10f
        private const val ROTATE_PER_PX = 0.004f
        private const val ROTATE_LIMIT = 0.8f
        private const val VELOCITY_WINDOW_MS = 120L
        private const val RELEASE_IDLE_MS = 80L
        private const val MAX_THEME_CELL_DELAY = 0.6
        private const val THEME_CELL_BLEND = 0.58
        private const val THEME_BACKGROUND_BLEND = 0.85
        private const val DECRYPTION_START = 34.12
        private const val DECRYPTION_END = 39.56
        private const val DECRYPTION_SPEED = 1.5
        private const val DECRYPTION_READY_DETAIL = 0.78
        private const val DECRYPTION_READY_LIFT = 3.3
        private const val CARD_HALF_WIDTH = 2.8f
        private const val CARD_BOTTOM = -0.3f
        private const val CARD_TOP = 4.1f
        private const val CARD_HALF_DEPTH = 1.2f
        private const val VIEW_Y_EXTENT = 6.5f
        private const val CANDIDATE_MARGIN = 1.18f
        private const val MAX_VISIBLE_LANES = 48
        private const val MAX_VISIBLE_ROWS = 400

        /** SceneMotion::Decryption 的 clarity 轨迹（reveal）。 */
        private val REVEAL_CURVE = listOf(
            38.84 to 0.0,
            38.92 to 0.28,
            39.0 to 0.51,
            39.16 to 0.74,
            39.32 to 0.94,
            39.56 to 1.0,
        )

        private val FRUSTUM_EDGES = arrayOf(
            0 to 1, 0 to 2, 0 to 4, 1 to 3, 1 to 5, 2 to 3,
            2 to 6, 3 to 7, 4 to 5, 4 to 6, 5 to 7, 6 to 7,
        )

        /** SceneMotion::track：单调 Hermite 插值；stationaryEnds 时两端速度归零。 */
        private fun track(keys: List<Pair<Double, Double>>, time: Double, stationaryEnds: Boolean): Double {
            if (keys.isEmpty()) return 0.0
            if (time <= keys.first().first) return keys.first().second
            val last = keys.size - 1
            if (time >= keys.last().first) return keys.last().second

            fun slope(index: Int): Double =
                (keys[index + 1].second - keys[index].second) / (keys[index + 1].first - keys[index].first)

            fun tangent(index: Int): Double {
                if (index == 0 || index == last) {
                    if (stationaryEnds) return 0.0
                    return slope(if (index == 0) 0 else last - 1)
                }
                val a = slope(index - 1)
                val b = slope(index)
                if (a * b <= 0) return 0.0
                val left = keys[index].first - keys[index - 1].first
                val right = keys[index + 1].first - keys[index].first
                val w0 = 2 * right + left
                val w1 = right + 2 * left
                return (w0 + w1) / (w0 / a + w1 / b)
            }

            var index = 0
            while (index < last && keys[index + 1].first < time) index++
            val span = keys[index + 1].first - keys[index].first
            val amount = (time - keys[index].first) / span
            val square = amount * amount
            val cube = square * amount
            return (2 * cube - 3 * square + 1) * keys[index].second +
                (cube - 2 * square + amount) * span * tangent(index) +
                (-2 * cube + 3 * square) * keys[index + 1].second +
                (cube - square) * span * tangent(index + 1)
        }
    }

    // ------------------------------------------------------------------
    // 配置项：宿主直接赋值，属性名 / 类型 / 默认值保持不变，
    // 只是 setter 里额外触发一次失效（按需渲染）。
    // ------------------------------------------------------------------

    @Volatile
    private var isPlayingState: Boolean = false

    /** 播放中：唱片自转（还要 [discRotationEnabled] 为真）。 */
    var isPlaying: Boolean
        get() = isPlayingState
        set(value) {
            isPlayingState = value
            requestInvalidate()
        }

    @Volatile
    private var targetDarkThemeState: Boolean = true

    /** 目标主题（深色）。主题波由 [toggleTheme] / [setThemeDark] 启动。 */
    var targetDarkTheme: Boolean
        get() = targetDarkThemeState
        set(value) {
            targetDarkThemeState = value
            requestInvalidate()
        }

    @Volatile
    private var targetDetailModeState: Boolean = false

    /** 详情态开关：详情页的镜头 / 抬升 / 解密过渡都跟着它走。 */
    var targetDetailMode: Boolean
        get() = targetDetailModeState
        set(value) {
            targetDetailModeState = value
            requestInvalidate()
        }

    @Volatile
    private var panelTopRatioState: Float = 0.51f

    /** 详情面板顶边占屏幕高度的比例（由 DetailSheet 布局回报；详情展开时 songPanelTop 收敛到该值）。 */
    var panelTopRatio: Float
        get() = panelTopRatioState
        set(value) {
            panelTopRatioState = value
            requestInvalidate()
        }

    @Volatile
    private var detailScopeState: CdDetailScope = CdDetailScope.EXTENDED

    /** 详情态取景范围：EXTENDED 保留邻卡精细盒体。 */
    var detailScope: CdDetailScope
        get() = detailScopeState
        set(value) {
            detailScopeState = value
            requestInvalidate()
        }

    @Volatile
    private var discRotationEnabledState: Boolean = true

    /** 是否允许唱片自转。 */
    var discRotationEnabled: Boolean
        get() = discRotationEnabledState
        set(value) {
            discRotationEnabledState = value
            requestInvalidate()
        }

    @Volatile
    private var reducedMotionState: Boolean = false

    /** 减弱动效：弹簧与过渡改为瞬时收敛；唱片自转不受它影响（与原实现一致）。 */
    var reducedMotion: Boolean
        get() = reducedMotionState
        set(value) {
            reducedMotionState = value
            requestInvalidate()
        }

    @Volatile
    private var animationSpeedState: Float = 1f

    /** 其他动画的时间步倍率：1f 为现有动画速度（设置项「2×」），0.5f 为「1×」。 */
    var animationSpeed: Float
        get() = animationSpeedState
        set(value) {
            animationSpeedState = value
            requestInvalidate()
        }

    @Volatile
    private var cdRotationSpeedState: Float = 1f

    /** CD 内盘旋转速度倍率：与 [animationSpeed] 分开设置（1f 为现有旋转速度）。 */
    var cdRotationSpeed: Float
        get() = cdRotationSpeedState
        set(value) {
            cdRotationSpeedState = value
            requestInvalidate()
        }

    // ------------------------------------------------------------------
    // 按需渲染：失效通知 + 「是否还需要下一帧」
    // ------------------------------------------------------------------

    /**
     * 请求重绘的回调（视图注册为 GLSurfaceView.requestRender()）。
     * 可能在任意线程被调用，回调自身必须线程安全；这里保证不抛异常、不阻塞。
     */
    @Volatile
    var onInvalidate: (() -> Unit)? = null

    /** 触发一次重绘；回调异常一律吞掉，避免把调用方（宿主线程）带崩。 */
    private fun requestInvalidate() {
        val callback = onInvalidate ?: return
        runCatching { callback() }
    }

    /**
     * 当前场景是否还需要继续渲染。
     *
     * 只有「非环境」动画在跑时才为真：镜头 / 主体弹簧、拖拽、惯性、详情过渡、
     * 唱片自转、开屏时间轴、脉冲、扫描衰减、主题波、解密时间轴。
     * 呼吸（[breathingPhase] / [idleGain]）与 [scanTime] 这类「没交互也在动」的环境效果不计入，
     * 它们在静止时会被原地冻结（见 [advanceLocked]）。
     */
    fun needsFrame(): Boolean = synchronized(lock) { sceneActiveLocked() }

    /** 开屏时间轴（秒）：[startBoot] 归零，随场景帧推进，到 [BootTimeline.DURATION] 自动结束。 */
    @Volatile
    var bootElapsed: Double = 0.0
        private set

    /** 是否处于 4 秒开屏。 */
    @Volatile
    var bootActive: Boolean = false
        private set

    /** 拖拽或惯性滚动使选中格位变化：（栏 key，栏内曲目序号）。 */
    var onCellChanged: ((String, Int) -> Unit)? = null

    /** 单击某个 CD（未发生拖拽）：（栏 key，栏内曲目序号）。 */
    var onCellTapped: ((String, Int) -> Unit)? = null

    private class Column(
        val id: Int,
        val key: String,
        val title: String,
        val count: Int,
        /** 曲目 0 所在的绝对行；曲目序号 = wrap(row - firstRow, count)。 */
        var firstRow: Int,
        /** 该栏记住的焦点行。 */
        var focusRow: Int,
    )

    /** SceneMotion::Spring：临界阻尼弹簧。 */
    private class Spring(var value: Double = 0.0, var velocity: Double = 0.0) {
        fun damp(target: Double, rate: Double, seconds: Double) {
            val delta = value - target
            val impulse = velocity + rate * delta
            val decay = exp(-rate * seconds)
            value = target + (delta + impulse * seconds) * decay
            velocity = (velocity - rate * impulse * seconds) * decay
        }

        fun reset(value: Double) {
            this.value = value
            velocity = 0.0
        }
    }

    private enum class MomentumPhase { Coasting, Snapping, Idle }

    /** SceneMotion::ArchiveMomentum：单轴惯性滑行 + 格位吸附。 */
    private class AxisMomentum(value: Double, velocity: Double) {
        val motion = Spring(value, velocity)
        var phase = if (abs(velocity) >= COAST_MIN_VELOCITY) MomentumPhase.Coasting else MomentumPhase.Snapping
        var target = floor(value + 0.5)

        fun step(seconds: Double, coasting: Boolean) {
            if (coasting) {
                val decay = exp(-FRICTION * seconds)
                motion.value += motion.velocity * (1.0 - decay) / FRICTION
                motion.velocity *= decay
                if (abs(motion.velocity) < COAST_END_VELOCITY) {
                    target = floor(motion.value + motion.velocity / FRICTION + 0.5)
                    phase = MomentumPhase.Snapping
                }
            } else if (phase == MomentumPhase.Snapping) {
                motion.damp(target, RATE_SNAP, seconds)
                if (abs(motion.value - target) < CONVERGED && abs(motion.velocity) < 0.005) {
                    motion.value = target
                    motion.velocity = 0.0
                    phase = MomentumPhase.Idle
                }
            }
        }
    }

    /** SceneMotion::ArchivePlaneMomentum：栏 + 行双轴。 */
    private class PlaneMomentum(lane: Double, row: Double, laneVelocity: Double, rowVelocity: Double) {
        val laneAxis = AxisMomentum(lane, laneVelocity)
        val rowAxis = AxisMomentum(row, rowVelocity)

        val phase: MomentumPhase
            get() = when {
                laneAxis.phase == MomentumPhase.Coasting || rowAxis.phase == MomentumPhase.Coasting ->
                    MomentumPhase.Coasting
                laneAxis.phase == MomentumPhase.Idle && rowAxis.phase == MomentumPhase.Idle ->
                    MomentumPhase.Idle
                else -> MomentumPhase.Snapping
            }

        fun step(seconds: Double) {
            val coasting = phase == MomentumPhase.Coasting
            laneAxis.step(seconds, coasting)
            rowAxis.step(seconds, coasting)
        }
    }

    private class DragSample(val timeMs: Long, val lane: Double, val row: Double)

    /** SceneMotion::ArchiveDrag：把屏幕位移同时逆投影到「栏 / 行」两条轨道。 */
    private class ArchiveDrag {
        var active = false
            private set
        var moved = false
            private set
        var valueLane = 0.0
            private set
        var valueRow = 0.0
            private set

        private var startX = 0f
        private var startY = 0f
        private var pointerX = 0f
        private var pointerY = 0f
        private var motionDirX = 0f
        private var motionDirY = 0f
        private var inverseLaneX = 0f
        private var inverseLaneY = 0f
        private var inverseRowX = 0f
        private var inverseRowY = 0f
        private var inverseValid = false
        private var lastMotionMs = Long.MIN_VALUE / 2
        private val samples = ArrayDeque<DragSample>()

        fun start(x: Float, y: Float, laneX: Float, laneY: Float, rowX: Float, rowY: Float, timeMs: Long) {
            active = false
            moved = false
            startX = x
            startY = y
            pointerX = x
            pointerY = y
            motionDirX = 0f
            motionDirY = 0f
            valueLane = 0.0
            valueRow = 0.0
            lastMotionMs = Long.MIN_VALUE / 2
            samples.clear()
            samples.add(DragSample(timeMs, 0.0, 0.0))
            val determinant = laneX * rowY - rowX * laneY
            val area = hypot(laneX, laneY) * hypot(rowX, rowY)
            inverseValid = area.isFinite() && area > 0f && abs(determinant) > area * 0.001f
            if (inverseValid) {
                inverseLaneX = rowY / determinant
                inverseLaneY = -rowX / determinant
                inverseRowX = -laneY / determinant
                inverseRowY = laneX / determinant
            }
        }

        fun move(x: Float, y: Float, timeMs: Long) {
            val dx = x - startX
            val dy = y - startY
            val distance = hypot(dx, dy)
            if (distance > TAP_SLOP_PX) moved = true
            if (!inverseValid || (!active && distance < DRAG_START_PX)) return
            active = true
            val nextLane = dx * inverseLaneX + dy * inverseLaneY
            val nextRow = dx * inverseRowX + dy * inverseRowY
            val previous = samples.lastOrNull()
            if (previous != null) {
                val deltaX = x - pointerX
                val deltaY = y - pointerY
                if (hypot(deltaX, deltaY) > 1e-9f) {
                    lastMotionMs = timeMs
                    if (deltaX * motionDirX + deltaY * motionDirY < 0f) {
                        samples.clear()
                        samples.add(previous)
                    }
                    motionDirX = deltaX
                    motionDirY = deltaY
                }
            }
            pointerX = x
            pointerY = y
            valueLane = nextLane.toDouble()
            valueRow = nextRow.toDouble()
            if (samples.lastOrNull()?.timeMs == timeMs) samples.removeLast()
            samples.add(DragSample(timeMs, valueLane, valueRow))
            while (samples.isNotEmpty() && timeMs - samples.first().timeMs > VELOCITY_WINDOW_MS) {
                samples.removeFirst()
            }
            while (samples.size > 32) samples.removeFirst()
        }

        fun releaseVelocity(nowMs: Long, reduced: Boolean): Pair<Double, Double> {
            if (reduced || samples.isEmpty() || nowMs - lastMotionMs > RELEASE_IDLE_MS) return 0.0 to 0.0
            val first = samples.first()
            val last = samples.last()
            if (last.timeMs - first.timeMs < 8L) return 0.0 to 0.0
            val scale = 1000.0 / (last.timeMs - first.timeMs)
            return (last.lane - first.lane) * scale to (last.row - first.row) * scale
        }

        fun stop() {
            active = false
        }
    }

    private class Pulse(val cell: CellCoord, val time: Double)

    /** 归位卡片：换格时旧主体的副本，按 lift / rotation 收敛后并回实例化架位。 */
    private class ReturningActor(
        val id: Int,
        val cell: CellCoord,
        val lift: Spring,
        var rotationY: Double,
        var returnY: Double?,
        var clarity: Double,
        val returningFromDetail: Boolean,
        var age: Double = 0.0,
        var position: Vec3 = Vec3(0f, 0f, 0f),
        var model: Mat4 = Mat4.identity(),
    )

    /** SceneMotion::ThemeWave：逐格续接的主题波。 */
    private class ThemeWave {
        var target = 1.0
            private set
        private var start = -10.0
        private var originLane = 0
        private var originRow = FIRST_ROW
        private var backgroundFrom = 1.0
        private val from = HashMap<Long, Double>()
        private val latest = HashMap<Long, Double>()

        fun set(dark: Boolean, time: Double, lane: Int, row: Int, immediate: Boolean = false) {
            val next = if (dark) 1.0 else 0.0
            if (next == target && !immediate) return
            backgroundFrom = if (immediate) next else background(time)
            from.clear()
            if (!immediate) from.putAll(latest)
            target = next
            start = if (immediate) time - 10.0 else time
            originLane = lane
            originRow = row
        }

        fun settled(time: Double): Boolean = time - start >= MAX_THEME_CELL_DELAY + THEME_CELL_BLEND

        fun background(time: Double): Double =
            backgroundFrom + (target - backgroundFrom) * ease((time - start) / THEME_BACKGROUND_BLEND)

        fun beginFrame() {
            latest.clear()
        }

        fun sample(lane: Int, row: Int, time: Double): Double {
            if (settled(time)) return target
            val key = (lane.toLong() shl 32) or (row.toLong() and 0xFFFFFFFFL)
            val delay = min(MAX_THEME_CELL_DELAY, abs(row - originRow) * 0.034 + abs(lane - originLane) * 0.11)
            val fromValue = from[key] ?: backgroundFrom
            val value = fromValue + (target - fromValue) * ease((time - start - delay) / THEME_CELL_BLEND)
            latest[key] = value
            return value
        }
    }

    /** SceneMotion::Decryption：详情页封面的解密清晰度。 */
    private class Decryption {
        var clarity = 0.0
            private set
        private var active = false
        private var elapsed = -1.0
        private val maxElapsed = (DECRYPTION_END - DECRYPTION_START) / DECRYPTION_SPEED

        fun enter(alreadyClear: Boolean) {
            if (active) return
            active = true
            elapsed = if (alreadyClear) maxElapsed else -1.0
            if (alreadyClear) finish()
        }

        fun leave() {
            active = false
            elapsed = -1.0
        }

        fun select(next: Double = 0.0) {
            leave()
            clarity = next
        }

        private fun finish() {
            elapsed = maxElapsed
            clarity = 1.0
        }

        /**
         * 清晰度是否还在变化：解密时间轴在跑（[active] 且已放行），
         * 或退出详情后的清晰度衰减未结束。等待放行期间画面不变，不算「在动」。
         */
        val moving: Boolean
            get() = if (active) {
                elapsed >= 0.0 && elapsed < maxElapsed - 1e-9
            } else {
                clarity > 0.0005
            }

        fun update(seconds: Double, ready: Boolean, reduced: Boolean) {
            if (!active) {
                clarity = if (reduced) 0.0 else clarity * exp(-max(0.0, seconds) * RATE_CLARITY_DECAY)
                if (clarity < 0.0001) clarity = 0.0
                return
            }
            if (reduced) {
                finish()
                return
            }
            if (elapsed < 0.0) {
                if (ready) elapsed = 0.0
            } else {
                elapsed = min(elapsed + max(0.0, seconds), maxElapsed)
            }
            if (elapsed >= 0.0) {
                val time = DECRYPTION_START + elapsed * DECRYPTION_SPEED
                val sampled = track(REVEAL_CURVE, time, true)
                clarity = when {
                    sampled > clarity -> sampled
                    time >= DECRYPTION_END -> 1.0
                    else -> clarity * exp(-max(0.0, seconds) * RATE_CLARITY_DECAY)
                }
            }
        }
    }

    private val lock = Any()
    private val columns = LinkedHashMap<String, Column>()
    private var nextColumnId = 1
    private var nextActorId = 3
    private var activeKey: String = ""

    // 主体格位：绝对坐标，栏按栏数循环、行按曲目数循环
    private var actorLane = 0
    private var actorRow = FIRST_ROW

    private val columnCamera = Spring((0 - 2) * LANE_PITCH.toDouble())
    private val rail = Spring(-2.17 - (FIRST_ROW - 15.5) * ROW_PITCH.toDouble())
    private val shoulder = Spring(FIRST_ROW.toDouble())
    private val laneFocus = Spring(0.0)
    private val actorLift = Spring()
    private var actorRotation = 0.0
    private var targetRotation = 0.0
    private var actorReturnY: Double? = null
    private var actorQuality = 0.0
    private var actorClarity = 0.0
    private var detailModeApplied = false

    private var reveal = 0.0
    private var detail = 0.0
    private var scanTime = 22.0
    private var scanBlend = 1.0
    private var lastInteraction = 0.0
    private var idleGain = 0.0
    private var pulseGain = 1.0
    private var breathingPhase = 0.0
    private var clearance = 0.0
    private var canInspect = false
    private var simTimeSec = 0.0
    private var lastTimeNs = 0L
    private var discAngle = 0f

    /** 相机（眼位 / 注视点 / 视场角）是否已经收敛到目标。 */
    private var cameraSettled = false

    private val themeWave = ThemeWave()
    private val decryption = Decryption()
    private val pulses = ArrayList<Pulse>()
    private val returning = ArrayList<ReturningActor>()
    private val laneLifts = HashMap<Int, Double>()
    private val fieldCache = HashMap<Long, Double>()
    private var focusReturning: ReturningActor? = null

    private var trackX = columnCamera.value
    private var trackZ = 0.0
    private var entryZ = -ENTRY_DEPTH
    private var actorBaseY = -4.6

    private var eye = Vec3(-62.26f, 35.98f, 43.28f)
    private var aim = Vec3(-0.5f, 1.1f, 0.4f)
    private var fovDeg = 6.15f
    private var fogFar = 47.0

    private var lastProjection: Mat4 = Mat4.identity()
    private var lastView: Mat4 = Mat4.identity()
    private var lastEye: Vec3 = eye
    private var lastActorPos: Vec3 = Vec3(0f, -4.6f, -2.17f)
    private var lastActorModel: Mat4 = Mat4.identity()
    private var lastWidth = 1
    private var lastHeight = 1
    private val drawnCells = ArrayList<CellCoord>()
    private val drawnMatrices = ArrayList<Mat4>()

    // 手势状态（NativeSceneInput）
    private var captured = false
    private var browsing = false
    private var inspecting = false
    private var holding = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var startTrackLane = 0.0
    private var startTrackRow = 0.0
    private var dragTrackActive = false
    private var dragTrackLane = 0.0
    private var dragTrackRow = 0.0
    private val drag = ArchiveDrag()
    private var momentum: PlaneMomentum? = null
    private var pendingCellChange: Pair<String, Int>? = null

    // ------------------------------------------------------------------
    // 栏位（歌单）管理
    // ------------------------------------------------------------------

    /** 当前栏曲目数（兼容旧调用；新增栏请用 [syncColumns]）。 */
    var trackCount: Int
        get() = synchronized(lock) { activeColumnLocked()?.count ?: 1 }
        set(value) {
            synchronized(lock) {
                val count = max(1, value)
                val column = activeColumnLocked() ?: Column(
                    nextColumnId++,
                    "default",
                    "默认歌单",
                    count,
                    actorRow,
                    actorRow,
                ).also {
                    columns[it.key] = it
                    activeKey = it.key
                }
                val selected = wrapIndex(actorRow - column.firstRow, count)
                columns[column.key] = Column(column.id, column.key, column.title, count, actorRow - selected, actorRow)
            }
            requestInvalidate()
        }

    val selectedTrackIndex: Int
        get() = synchronized(lock) { selectedIndexLocked() }

    val activeColumnKey: String
        get() = synchronized(lock) { activeKey }

    val columnCount: Int
        get() = synchronized(lock) { columns.size }

    /** 是否正在单指拖拽（越过拖拽阈值）。 */
    val isDragging: Boolean
        get() = synchronized(lock) { drag.active }

    /** 是否处于用户滚动中（按住浏览或惯性滑行）；期间外部不应强制对齐选中格位。 */
    val isUserScrolling: Boolean
        get() = synchronized(lock) { holding || momentum != null }

    fun columnKeys(): List<String> = synchronized(lock) { columns.keys.toList() }

    /** 某栏某曲目的封面纹理键；栏不存在时返回 -1。 */
    fun coverId(columnKey: String, trackIndex: Int): Int = synchronized(lock) {
        val column = columns[columnKey] ?: return@synchronized -1
        coverIdOf(column, trackIndex)
    }

    /**
     * 同步栏位表并指定当前栏。栏 id 稳定（封面纹理键不随栏序变化），新栏追加到末尾；
     * 当前栏变化时选中 CD 移到新栏（取离当前栏最近的循环副本），行取该栏记住的焦点。
     */
    fun syncColumns(specs: List<SceneColumnSpec>, activeColumnKey: String) {
        synchronized(lock) {
            val wanted = specs.filter { it.trackCount > 0 }
            val keep = wanted.map { it.key }.toSet()
            val previous = HashMap(columns)
            columns.keys.retainAll { it in keep }
            val rebuilt = LinkedHashMap<String, Column>()
            for (spec in wanted) {
                val count = max(1, spec.trackCount)
                val existing = previous[spec.key]
                rebuilt[spec.key] = if (existing == null) {
                    Column(nextColumnId++, spec.key, spec.title, count, actorRow, actorRow)
                } else {
                    // 曲目数变化：记住的格位不动，重新锚定 firstRow
                    val selected = wrapIndex(existing.focusRow - existing.firstRow, count)
                    Column(existing.id, spec.key, spec.title, count, existing.focusRow - selected, existing.focusRow)
                }
            }
            columns.clear()
            columns.putAll(rebuilt)
            if (columns.isEmpty()) {
                activeKey = ""
                actorLane = 0
                actorRow = FIRST_ROW
                momentum = null
                returning.clear()
                pulses.clear()
                return@synchronized
            }
            val target = columns[activeColumnKey] ?: columns.values.first()
            if (target.key != activeKey) {
                val fresh = previous[target.key] == null
                val lane = nearestCopy(laneIndexLocked(target.key), actorLane.toDouble(), columns.size)
                val row = nearestCopy(target.focusRow, actorRow.toDouble(), target.count)
                momentum = null
                dragTrackActive = false
                selectCellLocked(CellCoord(lane, row), notify = false)
                if (fresh) {
                    // 新出现的栏：镜头直接落到该栏，不横向滑入
                    columnCamera.reset((lane - 2) * LANE_PITCH.toDouble())
                }
            }
        }
        requestInvalidate()
    }

    /** 在当前栏内选中曲目（不触发回调）。 */
    fun selectTrack(index: Int) {
        synchronized(lock) {
            val column = activeColumnLocked() ?: return@synchronized
            val clamped = wrapIndex(index, column.count)
            val row = nearestCopy(column.firstRow + clamped, actorRow.toDouble(), column.count)
            selectCellLocked(CellCoord(actorLane, row), notify = false)
        }
        requestInvalidate()
    }

    /** 在当前栏内步进曲目并回调（2D 列表滚动步进用）。 */
    fun stepTrack(delta: Int) {
        var event: Pair<String, Int>? = null
        synchronized(lock) {
            val column = activeColumnLocked() ?: return@synchronized
            val next = wrapIndex(selectedIndexLocked() + delta, column.count)
            val row = nearestCopy(column.firstRow + next, actorRow.toDouble(), column.count)
            selectCellLocked(CellCoord(actorLane, row), notify = false)
            event = activeKey to next
        }
        event?.let { onCellChanged?.invoke(it.first, it.second) }
        requestInvalidate()
    }

    fun toggleTheme() {
        val next = !targetDarkTheme
        targetDarkTheme = next
        synchronized(lock) { themeWave.set(next, simTimeSec, actorLane, actorRow) }
    }

    fun setThemeDark(dark: Boolean) {
        if (dark == targetDarkTheme) return
        targetDarkTheme = dark
        synchronized(lock) { themeWave.set(dark, simTimeSec, actorLane, actorRow) }
    }

    /**
     * 进入 4 秒开屏：2D 圆圈层接管整屏，3D 场景冻结到 [BootTimeline.REVEAL_START] 之后才按
     * archive 视角暖场渐入。与 Qt 手机版一致，开屏期间不重播 3D 扫描波
     * （scanTime / scanBlend 保持归档态默认值）。
     */
    fun startBoot() {
        synchronized(lock) {
            bootActive = true
            bootElapsed = 0.0
            reveal = 0.0
            scanTime = 29.1
            scanBlend = 0.0
            decryption.select()
            actorLift.reset(0.0)
            momentum = null
            returning.clear()
            pulses.clear()
            lastInteraction = simTimeSec
        }
        requestInvalidate()
    }

    /** 「ENTER SYSTEM ↗」：跳过开屏，3D 场景立刻按 archive 视角渐入。 */
    fun skipBoot() {
        synchronized(lock) {
            if (!bootActive) return@synchronized
            bootActive = false
            bootElapsed = BootTimeline.DURATION
        }
        requestInvalidate()
    }

    // ------------------------------------------------------------------
    // 触控：双轴自由拖拽 / 惯性 / 点击拾取 / 详情旋转
    // ------------------------------------------------------------------

    fun onPointerDown(x: Float, y: Float) {
        synchronized(lock) {
            if (!canBrowseLocked() && !canInspect) return@synchronized
            captured = true
            moved = momentum != null
            downX = x
            downY = y
            lastX = x
            lastY = y
            browsing = canBrowseLocked()
            momentum = null
            if (browsing) {
                columnCamera.velocity = 0.0
                rail.velocity = 0.0
            }
            holding = browsing
            inspecting = !browsing && canInspect
            dragTrackActive = false
            startTrackLane = columnCamera.value
            startTrackRow = rail.value
            val basis = dragProjectionLocked()
            drag.start(x, y, basis[0], basis[1], basis[2], basis[3], nowMs())
        }
        requestInvalidate()
    }

    fun onPointerMove(x: Float, y: Float) {
        var event: Pair<String, Int>? = null
        synchronized(lock) {
            if (!captured) return@synchronized
            if (hypot(x - downX, y - downY) > TAP_SLOP_PX) moved = true
            if (browsing) {
                if (!canBrowseLocked()) {
                    resetPointerLocked()
                    return@synchronized
                }
                moveArchiveLocked(x, y)
                event = pendingCellChange
                pendingCellChange = null
            } else if (inspecting && canInspect) {
                targetRotation = (targetRotation + (x - lastX) * ROTATE_PER_PX.toDouble())
                    .coerceIn(-ROTATE_LIMIT.toDouble(), ROTATE_LIMIT.toDouble())
                lastX = x
                lastY = y
            }
        }
        event?.let { onCellChanged?.invoke(it.first, it.second) }
        requestInvalidate()
    }

    fun onPointerUp(x: Float, y: Float, cancelled: Boolean) {
        var tap: Pair<String, Int>? = null
        synchronized(lock) {
            if (!captured) return@synchronized
            if (browsing && canBrowseLocked() && !cancelled) {
                moveArchiveLocked(x, y)
                if (drag.active && !reducedMotion) {
                    val (laneVelocity, rowVelocity) = drag.releaseVelocity(nowMs(), false)
                    momentum = PlaneMomentum(
                        columnCamera.value / LANE_PITCH + 2.0,
                        (-rail.value - 2.17) / ROW_PITCH + 15.5,
                        laneVelocity,
                        rowVelocity,
                    )
                } else if (!drag.active && !moved) {
                    val cell = pickLocked(x, y)
                    if (cell != null) {
                        val same = cell.lane == actorLane && cell.row == actorRow
                        selectCellLocked(cell, notify = false)
                        // 与原项目一致：重复选中同一格也会发出涟漪
                        if (same) pulseLocked(cell)
                        tap = activeKey to selectedIndexLocked()
                    }
                }
            }
            resetPointerLocked(stopMomentum = false)
        }
        tap?.let { onCellTapped?.invoke(it.first, it.second) }
        requestInvalidate()
    }

    /** 多指落下或手势被系统打断：结束单指手势（保留正在进行的惯性）。 */
    fun onPointerCancel() {
        synchronized(lock) { resetPointerLocked(stopMomentum = false) }
        requestInvalidate()
    }

    // ------------------------------------------------------------------
    // 帧推进
    // ------------------------------------------------------------------

    fun stepAndBuildFrame(width: Int, height: Int): SceneFrameSnapshot {
        var event: Pair<String, Int>? = null
        val snapshot: SceneFrameSnapshot
        synchronized(lock) {
            val now = System.nanoTime()
            val wallDt = if (lastTimeNs == 0L) 0.016 else (now - lastTimeNs) / 1e9
            lastTimeNs = now
            // 仿真步长仍按 0.05 秒封顶（弹簧 / 惯性不能吃大步长）；
            // 开屏是墙钟动画（NativeSceneFrame：elapsed = time - m_bootStart），
            // 帧间隔稀疏时不能跟着仿真步长一起被压到 0.05 秒，否则 3.28 秒的开屏会被拉成几十秒。
            val rawDt = wallDt.coerceIn(0.001, 0.05)
            val bootDt = wallDt.coerceIn(0.001, 1.0)
            val seconds = rawDt * animationSpeed.coerceIn(0.1f, 4f)
            advanceLocked(seconds, bootDt)
            event = pendingCellChange
            pendingCellChange = null
            snapshot = buildFrameLocked(width, height, seconds)
        }
        event?.let { onCellChanged?.invoke(it.first, it.second) }
        return snapshot
    }

    /** 离线用例用：直接推进仿真时钟（跳过逐帧构建）。 */
    internal fun fastForwardForTest(seconds: Double) {
        synchronized(lock) {
            val steps = max(1, (seconds / 0.016).toInt())
            val step = seconds / steps
            repeat(steps) { advanceLocked(step) }
        }
    }

    /** 离线用例用：分别指定场景步长与墙钟步长（开屏时钟跟随墙钟）。 */
    internal fun advanceForTest(seconds: Double, rawSeconds: Double) {
        synchronized(lock) { advanceLocked(seconds, rawSeconds) }
    }

    /** 离线用例用：当前帧下「移动一栏 / 一行」的屏幕位移（x0, y0, x1, y1）。 */
    internal fun dragBasisForTest(): FloatArray = synchronized(lock) { dragProjectionLocked() }

    /** NativeScene::update（非开场镜头）。 */
    private fun advanceLocked(seconds: Double, rawSeconds: Double = seconds) {
        // 环境量（呼吸 / 扫描时间）只在场景本身有非环境动画时推进：
        // 画面已经静止时它们原地冻结，重新动起来时不会出现跳变。
        // 这里刻意不含「相机收敛」：环境冻结后相机还会继续收敛到冻结后的目标，
        // 否则相机会一直追着呼吸摆动，场景永远停不下来。
        val envActive = sceneAnimatingLocked()
        if (bootActive) {
            // 开屏是固定 3.28 秒的墙钟动画（NativeSceneFrame：elapsed = time - m_bootStart），
            // 不随「其他动画播放速度」缩放；场景自身的动画仍按 seconds 推进。
            bootElapsed += rawSeconds
            if (bootElapsed >= BootTimeline.DURATION) {
                // NativeSceneFrame：elapsed >= 3.28 切回 archive。
                bootElapsed = BootTimeline.DURATION
                bootActive = false
            } else if (bootElapsed < BootTimeline.REVEAL_START) {
                // 前段 3D 场景完全冻结（NativeSceneFrame：elapsed < 2.68 不调用 update）；
                // 只按当前 reveal 刷新入场位移，避免重播时冻结帧与放行帧之间跳变。
                entryZ = -ENTRY_DEPTH * (1.0 - reveal)
                trackZ = entryZ + rail.value
                return
            }
        }
        simTimeSec += seconds
        themeWave.beginFrame()
        val blend = 1.0 - exp(-seconds * (if (reducedMotion) RATE_REDUCED else RATE_BLEND))
        reveal = lerp(reveal, 1.0, blend)

        if (targetDetailMode != detailModeApplied) {
            detailModeApplied = targetDetailMode
            if (targetDetailMode) {
                decryption.enter(scanBlend > 0.9 && decryption.clarity > 0.999)
                actorReturnY = null
            } else {
                decryption.leave()
                targetRotation = 0.0
                if (actorRotation != 0.0) actorReturnY = lastActorPos.y.toDouble()
            }
        }
        actorRotation = if (targetDetailMode) {
            lerp(actorRotation, targetRotation, blend)
        } else {
            returnAngleStep(actorRotation, seconds, reducedMotion)
        }
        // 扫描时间属于环境量：静止时冻结（扫描波本身靠 scanBlend 衰减收尾，衰减不冻结）。
        if (envActive) scanTime += seconds
        scanBlend *= exp(-seconds * 3.0)

        if (!canBrowseLocked() && (holding || momentum != null)) resetPointerLocked()
        momentum?.let { active ->
            active.step(seconds)
            navigatePlaneLocked(active.laneAxis.motion.value, active.rowAxis.motion.value)
            lastInteraction = simTimeSec
        }

        // 详情态：镜头先跟随正在归位的唱片，再把轨道滑向新唱片
        val focus = focusReturningLocked()
        val previewLane = (focus?.cell?.lane ?: actorLane).toDouble()
        val previewRow = (focus?.cell?.row ?: actorRow).toDouble()
        val liftedLane = focus?.cell?.lane ?: actorLane

        // 所在栏整体抬起 0.28
        if (!laneLifts.containsKey(liftedLane)) laneLifts[liftedLane] = 0.0
        val liftBlend = if (reducedMotion) 1.0 else 1.0 - exp(-seconds * RATE_LANE_LIFT)
        for (lane in laneLifts.keys.toList()) {
            val target = if (lane == liftedLane) LANE_LIFT else 0.0
            val next = lerp(laneLifts[lane] ?: 0.0, target, liftBlend)
            if (target == 0.0 && next < 0.0001) laneLifts.remove(lane) else laneLifts[lane] = next
        }

        shoulder.damp(previewRow, if (reducedMotion) RATE_REDUCED else RATE_SHOULDER, seconds)
        laneFocus.damp(previewLane, if (reducedMotion) RATE_REDUCED else RATE_LANE_FOCUS, seconds)

        val detailColumnX = (actorLane - 2) * LANE_PITCH.toDouble()
        val detailRailZ = -2.17 - (actorRow - 15.5) * ROW_PITCH.toDouble()
        if (!holding && momentum == null) {
            if (reducedMotion) {
                columnCamera.reset(detailColumnX)
                rail.reset(detailRailZ)
            } else {
                columnCamera.damp(detailColumnX, RATE_CAMERA, seconds)
                rail.damp(detailRailZ, RATE_CAMERA, seconds)
            }
        }
        momentum?.let { active ->
            columnCamera.value = (active.laneAxis.motion.value - 2.0) * LANE_PITCH
            rail.value = -2.17 - (active.rowAxis.motion.value - 15.5) * ROW_PITCH
            columnCamera.velocity = active.laneAxis.motion.velocity * LANE_PITCH
            rail.velocity = -active.rowAxis.motion.velocity * ROW_PITCH
            if (active.phase == MomentumPhase.Idle) momentum = null
        }
        if (dragTrackActive) {
            columnCamera.reset(dragTrackLane)
            rail.reset(dragTrackRow)
        }
        trackX = columnCamera.value

        pulses.removeAll { simTimeSec - it.time >= PULSE_LIFE }
        val aligningCopy = returning.any { it.returnY != null }
        // 空闲 2.5 秒后才恢复呼吸；任何交互都会立刻把呼吸压回去
        val idle = !reducedMotion && reveal > 0.0 && !targetDetailMode && detail < 0.01 &&
            actorReturnY == null && !aligningCopy && simTimeSec - lastInteraction > IDLE_DELAY_SECONDS
        // 呼吸与空闲增益属于环境量：只在场景本身有动画时推进，静止时原地冻结。
        // 绝不突然把 idleGain 归零，否则重新动起来时画面会跳一下。
        if (envActive) {
            idleGain = lerp(
                idleGain,
                if (idle) 1.0 else 0.0,
                1.0 - exp(-seconds * (if (idle) RATE_IDLE_ON else RATE_IDLE_OFF)),
            )
            if (!reducedMotion) breathingPhase += seconds
        }
        pulseGain = lerp(
            pulseGain,
            if (targetDetailMode || actorReturnY != null || aligningCopy) 0.0 else 1.0,
            1.0 - exp(-seconds * RATE_PULSE_GAIN),
        )
        fieldCache.clear()
        actorBaseY = -4.6 + fieldHeight(actorRow.toDouble(), actorLane.toDouble())

        val waitingToExtract = !reducedMotion && (focus != null ||
            abs(columnCamera.value - detailColumnX) > 0.9 || abs(rail.value - detailRailZ) > 0.45)
        val holdY = actorReturnY
        if (holdY != null && actorRotation != 0.0) {
            actorLift.reset(holdY - actorBaseY)
        } else {
            actorReturnY = null
            var target = PREVIEW_LIFT
            if (targetDetailMode) {
                target = if (waitingToExtract) 0.0 else DETAIL_LIFT
            } else if (returning.any {
                    it.returnY != null && it.cell.lane == actorLane && abs(it.cell.row - actorRow) < 5
                }
            ) {
                target = 0.0
            }
            if (reducedMotion && !targetDetailMode) {
                actorLift.reset(target)
            } else {
                actorLift.damp(target, if (reducedMotion) RATE_REDUCED else RATE_LIFT, seconds)
            }
        }
        val cameraTarget = when {
            targetDetailMode -> if (waitingToExtract) 0.0 else smooth((actorLift.value - 0.8) / 2.4)
            actorReturnY != null -> detail
            else -> smooth((actorLift.value - PREVIEW_LIFT) / (DETAIL_LIFT - PREVIEW_LIFT))
        }
        detail = lerp(detail, cameraTarget, blend)
        decryption.update(
            seconds,
            detail > DECRYPTION_READY_DETAIL && actorLift.value > DECRYPTION_READY_LIFT,
            reducedMotion,
        )
        actorQuality = smooth(actorLift.value / 0.4)
        actorClarity = if (reducedMotion) (if (targetDetailMode) 1.0 else 0.0) else decryption.clarity
        entryZ = -ENTRY_DEPTH * (1.0 - reveal)
        trackZ = entryZ + rail.value

        for (index in returning.indices.reversed()) {
            val actor = returning[index]
            actor.age += seconds
            actor.rotationY = returnAngleStep(actor.rotationY, seconds, reducedMotion)
            val actorHoldY = actor.returnY
            if (actorHoldY != null) {
                val baseY = -4.6 + fieldHeight(actor.cell.row.toDouble(), actor.cell.lane.toDouble())
                actor.lift.reset(actorHoldY - baseY)
                if (actor.rotationY == 0.0) actor.returnY = null
            } else {
                actor.lift.reset(returningLiftStep(actor.lift.value, seconds, reducedMotion))
            }
            actor.clarity = if (reducedMotion) 0.0 else actor.clarity * exp(-seconds * RATE_CLARITY_DECAY)
            val settledLift = if (actor.returningFromDetail) CONVERGED else SETTLED_LIFT
            if (actor.returnY == null && abs(actor.lift.value) < settledLift &&
                abs(actor.rotationY) < CONVERGED
            ) {
                returning.removeAt(index)
            }
        }
        if (isPlaying && discRotationEnabled) {
            // 唱片旋转走自己的速度倍率，不受其他动画速度影响
            val spin = rawSeconds * cdRotationSpeed.coerceIn(0.1f, 4f)
            discAngle = (discAngle + spin.toFloat() * 0.9f) % (2f * PI.toFloat())
        }
        focusReturning = if (focus != null && returning.contains(focus)) focus else null
    }

    private fun buildFrameLocked(width: Int, height: Int, seconds: Double): SceneFrameSnapshot {
        val w = max(1, width).toFloat()
        val h = max(1, height).toFloat()
        val aspect = w / h
        val portrait = aspect < 1.05f
        val mobile = aspect < 1f
        val rad = (PI / 180.0).toFloat()
        val detailF = detail.toFloat()

        // ---- 相机：NativeSceneCamera::updateCamera（非开场镜头，orbit = settle = 1）----
        val yaw = 59.0f * rad
        val elevation = 19.0f * rad
        val span = 7.33
        val distance = lerp(140.0, 72.0, detail)
        var cameraAim = Vec3(-1.091f, -0.045f, 0.481f)
        val archiveDirection = Vec3(
            -sin(yaw) * cos(elevation),
            sin(elevation),
            cos(yaw) * cos(elevation),
        )
        val focus = focusReturning
        val focusRotation = (focus?.rotationY ?: actorRotation).toFloat()
        // 竖屏沿唱片正面法线观察：旋转唱片时镜头跟着转
        val detailDirection = if (mobile) {
            Vec3(sin(focusRotation), 0f, cos(focusRotation))
        } else {
            Vec3(-0.277f, 0.238f, 0.931f)
        }
        val direction = archiveDirection.lerp(detailDirection, detailF).normalized()
        val right = Vec3(0f, 1f, 0f).cross(direction).normalized()
        val up = direction.cross(right).normalized()

        val compact = !portrait && w < 1100f
        val baseSpan = lerp(span, 5.9, detail)
        val portraitDetail = max(6.3 / aspect.toDouble(), 3.7 * h / max(100.0, 0.54 * h - 156.0))
        var viewSpan = max(baseSpan, baseSpan * (16.0 / 9.0) / aspect.toDouble())
        var anchorX = 550.0 / 1920.0
        var anchorY = 560.0 / 1080.0
        if (portrait) {
            viewSpan = max(baseSpan, lerp(8.4 / aspect.toDouble(), portraitDetail, detail))
            anchorX = 0.5
            anchorY = 0.27 + 34.0 / h
        } else if (compact) {
            anchorX = 0.27
            anchorY = 0.49
        }
        val pixelScale = h / viewSpan.toFloat()
        if (portrait) {
            // 竖屏主界面的 tab 列表占住下部，唱片锚点相应上移
            val baseline = settlingWave(0.0)
            cameraAim = Vec3(0f, (-4.6 + baseline + 0.4 + 1.85).toFloat(), -2.17f) +
                up * ((((if (mobile) 0.26 else 0.36) - 0.5).toFloat()) * h / pixelScale)
        }
        val focusPosition = focus?.let { returningPositionLocked(it) } ?: actorPositionLocked()
        var detailAim = focusPosition + Vec3(0f, 1.85f, 0f)
        detailAim += right * ((0.5 - anchorX).toFloat() * w / pixelScale)
        detailAim += up * ((anchorY - 0.5).toFloat() * h / pixelScale)
        cameraAim = cameraAim.lerp(detailAim, detailF)

        val prevEye = eye
        val prevAim = aim
        val prevFov = fovDeg
        val desiredEye = cameraAim + direction * distance.toFloat()
        val eyeBlend = if (reducedMotion) 1f else (1.0 - exp(-seconds * RATE_EYE)).toFloat()
        eye = eye.lerp(desiredEye, eyeBlend)
        aim = aim.lerp(cameraAim, eyeBlend)
        val targetFov = (2.0 * atan(viewSpan / (2.0 * distance)) / rad).toFloat()
        fovDeg += (targetFov - fovDeg) * eyeBlend
        // 相机是否已经收敛：看这一帧眼位 / 注视点 / 视场角实际移动了多少。
        // 眼位是 Float32：误差小到 ULP 以下后 lerp 不再改变数值（量化停滞），
        // 只看「误差阈值」会永远卡在停滞点，所以同时看位移。
        cameraSettled = (eye - prevEye).length() < CAMERA_MOVE_EPS &&
            (aim - prevAim).length() < CAMERA_MOVE_EPS &&
            abs(fovDeg - prevFov) < CAMERA_MOVE_EPS &&
            (eye - desiredEye).length() < CAMERA_EPS &&
            (aim - cameraAim).length() < CAMERA_EPS

        val renderedDistance = (eye - aim).length()
        val bgTheme = themeWave.background(simTimeSec)
        val fogNear = renderedDistance + lerp(5.0 - 4.0 * bgTheme, -1.0, detail).toFloat()
        fogFar = renderedDistance + lerp(25.0 - 9.0 * bgTheme, 12.0, detail)

        val projection = Mat4.perspective(fovDeg, aspect, 5f, 300f)
        val detailProgress = smooth((detail - 0.25) / 0.55)
        val archiveOffset = (1.0 - detailProgress).toFloat()
        projection.m[8] += 0.16f * archiveOffset
        projection.m[9] += 0.20f * archiveOffset
        val aoProjection = Mat4(projection.m.copyOf())
        val view = Mat4.viewLookAt(eye, aim)
        val coverage = Frustum(projection * view)

        lastProjection = projection
        lastView = view
        lastEye = eye
        lastWidth = max(1, width)
        lastHeight = max(1, height)

        // ---- 可见格位（NativeScene::visibleCells）----
        val cells = visibleCellsLocked(aspect, projection, view)
        val actorCell = CellCoord(actorLane, actorRow)
        val returningCells = returning.map { it.cell }.toSet()
        val extended = detailScope == CdDetailScope.EXTENDED

        val instMatrices = ArrayList<Float>(max(64, cells.size) * 16)
        val instStates = ArrayList<Float>(max(64, cells.size) * 4)
        val heroActors = mutableListOf<CardActorState>()
        drawnCells.clear()
        drawnMatrices.clear()

        val tilt = 0.024f * (1f - detailF)
        for (cell in cells) {
            if (cell == actorCell || cell in returningCells) continue
            val column = columnAtLaneLocked(cell.lane) ?: continue
            val position = Vec3(
                ((cell.lane - 2) * LANE_PITCH - trackX).toFloat(),
                (-4.6 + fieldHeight(cell.row.toDouble(), cell.lane.toDouble())).toFloat(),
                ((cell.row - 15.5) * ROW_PITCH + trackZ).toFloat(),
            )
            if (!coverage.intersectsAabb(
                    Vec3(position.x - CARD_HALF_WIDTH, position.y + CARD_BOTTOM, position.z - CARD_HALF_DEPTH),
                    Vec3(position.x + CARD_HALF_WIDTH, position.y + CARD_TOP, position.z + CARD_HALF_DEPTH),
                )
            ) {
                continue
            }
            val slope = (
                fieldHeight(cell.row + 0.5, cell.lane.toDouble()) -
                    fieldHeight(cell.row - 0.5, cell.lane.toDouble())
                ).toFloat()
            val cellTheme = themeWave.sample(cell.lane, cell.row, simTimeSec).toFloat()
            val index = wrapIndex(cell.row - column.firstRow, column.count)

            // 「全视野」：选中栏左 4 右 10 邻卡保留完整盒体与封面细节；「仅显示选中 CD」只留焦点卡
            if (extended && cell.lane == actorLane && cell.row - actorRow in HERO_MIN..HERO_MAX) {
                val heroModel = Mat4.compose(position, rx = slope * tilt)
                // 邻卡同样参与拾取（drawnCells / drawnMatrices 只用于点击检测，不会重复绘制）
                drawnCells += cell
                drawnMatrices += heroModel
                heroActors += CardActorState(
                    cell = cell,
                    model = heroModel,
                    quality = 1f,
                    clarity = 0f,
                    theme = cellTheme,
                    isSelected = false,
                    isNeighborDetail = true,
                    discAngle = 0f,
                    coverId = coverIdOf(column, index),
                    trackIndex = index,
                )
                continue
            }

            val model = Mat4.compose(position, rx = slope * tilt)
            drawnCells += cell
            drawnMatrices += model
            for (value in model.m) instMatrices.add(value)
            instStates.add(0f) // quality
            instStates.add(0f) // clarity
            instStates.add(cellTheme)
            instStates.add(0f) // mode
        }

        // ---- 主体与归位卡片 ----
        val actorColumn = columnAtLaneLocked(actorLane)
        val actorIndex = selectedIndexLocked()
        val actorSlope = (
            fieldHeight(actorRow + 0.5, actorLane.toDouble()) -
                fieldHeight(actorRow - 0.5, actorLane.toDouble())
            ).toFloat()
        val actorPosition = actorPositionLocked()
        val actorModel = Mat4.compose(
            actorPosition,
            rx = actorSlope * tilt * (1f - actorQuality.toFloat()),
            ry = actorRotation.toFloat(),
        )
        lastActorPos = actorPosition
        lastActorModel = actorModel
        heroActors += CardActorState(
            cell = actorCell,
            model = actorModel,
            quality = actorQuality.toFloat(),
            clarity = actorClarity.toFloat(),
            theme = themeWave.sample(actorLane, actorRow, simTimeSec).toFloat(),
            isSelected = true,
            isNeighborDetail = false,
            discAngle = discAngle,
            coverId = actorColumn?.let { coverIdOf(it, actorIndex) } ?: -1,
            trackIndex = actorIndex,
        )

        for (actor in returning) {
            val position = returningPositionLocked(actor)
            val quality = smooth(actor.lift.value / 0.4)
            val slope = (
                fieldHeight(actor.cell.row + 0.5, actor.cell.lane.toDouble()) -
                    fieldHeight(actor.cell.row - 0.5, actor.cell.lane.toDouble())
                ).toFloat()
            val model = Mat4.compose(
                position,
                rx = slope * tilt * (1f - quality.toFloat()),
                ry = actor.rotationY.toFloat(),
            )
            actor.position = position
            actor.model = model
            val column = columnAtLaneLocked(actor.cell.lane)
            val index = column?.let { wrapIndex(actor.cell.row - it.firstRow, it.count) } ?: 0
            heroActors += CardActorState(
                cell = actor.cell,
                model = model,
                quality = quality.toFloat(),
                clarity = actor.clarity.toFloat(),
                theme = themeWave.sample(actor.cell.lane, actor.cell.row, simTimeSec).toFloat(),
                isSelected = false,
                isNeighborDetail = false,
                discAngle = 0f,
                coverId = column?.let { coverIdOf(it, index) } ?: -1,
                trackIndex = index,
                isReturning = true,
            )
        }

        // 远 -> 近排序主列焦点与邻近卡片，确保半透明玻璃外壳叠加顺序正确
        heroActors.sortByDescending { actor ->
            val p = Vec3(actor.model.m[12], actor.model.m[13], actor.model.m[14])
            (p - eye).lengthSquared()
        }

        // ---- 可检视（详情态旋转）与净空 ----
        var neighborTop = -1e100
        for (row in actorRow - 5..actorRow + 5) {
            if (row != actorRow) {
                neighborTop = max(neighborTop, -4.6 + fieldHeight(row.toDouble(), actorLane.toDouble()) + 3.76)
            }
        }
        for (actor in returning) {
            if (actor.cell.lane == actorLane && abs(actor.cell.row - actorRow) <= 5) {
                neighborTop = max(neighborTop, actor.position.y + 3.76)
            }
        }
        clearance = actorPosition.y - neighborTop
        canInspect = targetDetailMode && detail > 0.9 && pulseGain < 0.01 && clearance > 0.3

        val (bgLightR, bgLightG, bgLightB) = BakedAssets.srgbHexToLinear(0xEAE5E1)
        val (bgDarkR, bgDarkG, bgDarkB) = BakedAssets.srgbHexToLinear(0x11181B)
        val (fogDarkR, fogDarkG, fogDarkB) = BakedAssets.srgbHexToLinear(0x263136)
        val (floorLightR, floorLightG, floorLightB) = BakedAssets.srgbHexToLinear(0xD8C9B9)
        val (floorDarkR, floorDarkG, floorDarkB) = BakedAssets.srgbHexToLinear(0x192125)

        val fogColor = Vec3(
            bgLightR + (fogDarkR - bgLightR) * bgTheme.toFloat(),
            bgLightG + (fogDarkG - bgLightG) * bgTheme.toFloat(),
            bgLightB + (fogDarkB - bgLightB) * bgTheme.toFloat(),
        )
        val backgroundColor = Vec3(
            bgLightR + (bgDarkR - bgLightR) * bgTheme.toFloat(),
            bgLightG + (bgDarkG - bgLightG) * bgTheme.toFloat(),
            bgLightB + (bgDarkB - bgLightB) * bgTheme.toFloat(),
        )
        val floorColor = Vec3(
            floorLightR + (floorDarkR - floorLightR) * bgTheme.toFloat(),
            floorLightG + (floorDarkG - floorLightG) * bgTheme.toFloat(),
            floorLightB + (floorDarkB - floorLightB) * bgTheme.toFloat(),
        )

        return SceneFrameSnapshot(
            view = view,
            projection = projection,
            aoProjection = aoProjection,
            eye = eye,
            fogColor = fogColor,
            backgroundColor = backgroundColor,
            fogNear = fogNear,
            fogFar = fogFar.toFloat(),
            theme = bgTheme.toFloat(),
            detail = detailF,
            songPanelTop = lerp(0.58, panelTopRatio.toDouble(), detail).toFloat(),
            emitterWorld = actorModel,
            emitterInverse = actorModel.inverse(),
            lightPower = 1f,
            floorModel = Mat4.compose(Vec3(0f, -4.63f, 0f), rx = (-PI / 2.0).toFloat()),
            floorColor = floorColor,
            rackInstances = RackInstanceData(
                matrices = instMatrices.toFloatArray(),
                states = instStates.toFloatArray(),
                instanceCount = instStates.size / 4,
            ),
            heroActors = heroActors,
        )
    }

    // ------------------------------------------------------------------
    // 按需渲染：活动判定
    // ------------------------------------------------------------------

    /**
     * 场景是否还有「非环境」动画在跑（调用方持有 [lock]）。
     *
     * 逐条对应会改变画面的路径：
     *  - 开屏时间轴 [bootActive]
     *  - 手指按下 / 拖拽 [captured]、惯性滑行 [momentum]
     *  - 唱片自转 [isPlaying] && [discRotationEnabled]
     *  - 主题波 [themeWave]
     *  - 选中涟漪 [pulses]
     *  - 扫描波衰减 [scanBlend]
     *  - 解密时间轴与清晰度衰减 [decryption]
     *  - 归位卡片 [returning]、主体归位保持 [actorReturnY]
     *  - 详情态唱片旋转 [actorRotation] / [targetRotation]
     *  - 脉冲增益 [pulseGain]
     *  - 入场位移 [reveal]、详情过渡 [detail]
     *  - 弹簧收敛（轨道 / 肩部 / 栏焦点 / 主体抬升）、所在栏抬升、相机收敛
     *
     * 呼吸（[breathingPhase] / [idleGain]）与 [scanTime] 属于环境效果，不计入：
     * 它们在画面静止时被原地冻结（见 [advanceLocked]），所以画面能真正停住。
     */
    private fun sceneAnimatingLocked(): Boolean {
        if (bootActive) return true
        if (captured) return true
        if (momentum != null) return true
        if (isPlaying && discRotationEnabled) return true
        if (!themeWave.settled(simTimeSec)) return true
        if (pulses.isNotEmpty()) return true
        if (scanBlend > SCAN_BLEND_EPS) return true
        if (decryption.moving) return true
        if (returning.isNotEmpty()) return true
        if (actorReturnY != null) return true
        if (abs(actorRotation - targetRotation) > CONVERGED) return true
        if (abs(pulseGain - pulseGainTargetLocked()) > PULSE_GAIN_EPS) return true
        if (abs(reveal - 1.0) > CONVERGED) return true
        if (abs(detail - detailTargetLocked()) > DETAIL_EPS) return true
        if (!springsSettledLocked()) return true
        if (!laneLiftsSettledLocked()) return true
        return false
    }

    /**
     * 场景是否还需要出下一帧。
     *
     * 除了自身动画，相机（眼位 / 注视点 / 视场角）也必须收敛到位：
     * 环境量冻结后相机会继续收敛到冻结后的目标，收敛完才算真正静止。
     */
    private fun sceneActiveLocked(): Boolean = sceneAnimatingLocked() || !cameraSettled

    /** 详情态镜头跟随的归位卡片（[advanceLocked] 与收敛判定共用同一判定）。 */
    private fun focusReturningLocked(): ReturningActor? {
        if (reducedMotion || !targetDetailMode) return null
        for (index in returning.indices.reversed()) {
            val candidate = returning[index]
            if (candidate.returningFromDetail &&
                (candidate.returnY != null || candidate.lift.value > RETURNED_LIFT)
            ) {
                return candidate
            }
        }
        return null
    }

    /** 轨道 / 肩部 / 栏焦点 / 主体抬升是否都已收敛到目标。 */
    private fun springsSettledLocked(): Boolean {
        val laneTarget = (actorLane - 2) * LANE_PITCH.toDouble()
        val rowTarget = -2.17 - (actorRow - 15.5) * ROW_PITCH.toDouble()
        if (abs(columnCamera.value - laneTarget) > CONVERGED) return false
        if (abs(columnCamera.velocity) > CONVERGED) return false
        if (abs(rail.value - rowTarget) > CONVERGED) return false
        if (abs(rail.velocity) > CONVERGED) return false
        val focus = focusReturningLocked()
        val previewRow = (focus?.cell?.row ?: actorRow).toDouble()
        val previewLane = (focus?.cell?.lane ?: actorLane).toDouble()
        if (abs(shoulder.value - previewRow) > CONVERGED) return false
        if (abs(shoulder.velocity) > CONVERGED) return false
        if (abs(laneFocus.value - previewLane) > CONVERGED) return false
        if (abs(laneFocus.velocity) > CONVERGED) return false
        if (abs(actorLift.value - actorLiftTargetLocked()) > CONVERGED) return false
        if (abs(actorLift.velocity) > CONVERGED) return false
        return true
    }

    /** 所在栏抬升是否已收敛（抬起的栏 0.28，其余 0）。 */
    private fun laneLiftsSettledLocked(): Boolean {
        val lifted = focusReturningLocked()?.cell?.lane ?: actorLane
        for ((lane, value) in laneLifts) {
            val target = if (lane == lifted) LANE_LIFT else 0.0
            if (abs(value - target) > CONVERGED) return false
        }
        return true
    }

    /** 主体抬升目标（与 [advanceLocked] 同一判定）。 */
    private fun actorLiftTargetLocked(): Double {
        val detailColumnX = (actorLane - 2) * LANE_PITCH.toDouble()
        val detailRailZ = -2.17 - (actorRow - 15.5) * ROW_PITCH.toDouble()
        val waitingToExtract = !reducedMotion && (focusReturningLocked() != null ||
            abs(columnCamera.value - detailColumnX) > 0.9 || abs(rail.value - detailRailZ) > 0.45)
        if (targetDetailMode) return if (waitingToExtract) 0.0 else DETAIL_LIFT
        val aligning = returning.any {
            it.returnY != null && it.cell.lane == actorLane && abs(it.cell.row - actorRow) < 5
        }
        return if (aligning) 0.0 else PREVIEW_LIFT
    }

    /** 详情过渡目标（与 [advanceLocked] 的 cameraTarget 同一判定）。 */
    private fun detailTargetLocked(): Double {
        val detailColumnX = (actorLane - 2) * LANE_PITCH.toDouble()
        val detailRailZ = -2.17 - (actorRow - 15.5) * ROW_PITCH.toDouble()
        val waitingToExtract = !reducedMotion && (focusReturningLocked() != null ||
            abs(columnCamera.value - detailColumnX) > 0.9 || abs(rail.value - detailRailZ) > 0.45)
        return when {
            targetDetailMode -> if (waitingToExtract) 0.0 else smooth((actorLift.value - 0.8) / 2.4)
            actorReturnY != null -> detail
            else -> smooth((actorLift.value - PREVIEW_LIFT) / (DETAIL_LIFT - PREVIEW_LIFT))
        }
    }

    /** 脉冲增益目标（与 [advanceLocked] 同一判定）。 */
    private fun pulseGainTargetLocked(): Double =
        if (targetDetailMode || actorReturnY != null || returning.any { it.returnY != null }) 0.0 else 1.0

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    private fun activeColumnLocked(): Column? = columns[activeKey] ?: columns.values.firstOrNull()

    private fun laneIndexLocked(key: String): Int = columns.keys.indexOf(key).coerceAtLeast(0)

    private fun columnAtLaneLocked(lane: Int): Column? =
        if (columns.isEmpty()) null else columns.values.elementAtOrNull(wrapIndex(lane, columns.size))

    private fun selectedIndexLocked(): Int {
        val column = activeColumnLocked() ?: return 0
        return wrapIndex(actorRow - column.firstRow, column.count)
    }

    private fun coverIdOf(column: Column, trackIndex: Int): Int = column.id * 10000 + trackIndex

    private fun wrapIndex(value: Int, count: Int): Int {
        val safe = max(1, count)
        return ((value % safe) + safe) % safe
    }

    /** NativeScene.cpp 的 nearestCopy：取离 center 最近的循环副本。 */
    private fun nearestCopy(value: Int, center: Double, period: Int): Int {
        if (period <= 0) return value
        val quotient = (center - value) / period
        val rounded = if (quotient >= 0) floor(quotient + 0.5) else -floor(-quotient + 0.5)
        return value + rounded.toInt() * period
    }

    private fun canBrowseLocked(): Boolean = !targetDetailMode && detail < 0.2 && reveal >= 0.8

    private fun resetPointerLocked(stopMomentum: Boolean = true) {
        captured = false
        browsing = false
        inspecting = false
        holding = false
        dragTrackActive = false
        drag.stop()
        if (stopMomentum && momentum != null) {
            columnCamera.velocity = 0.0
            rail.velocity = 0.0
            momentum = null
        }
    }

    /** NativeScene::moveArchive：拖拽直接驱动轨道（不夹紧），选中格位持续跟随。 */
    private fun moveArchiveLocked(x: Float, y: Float) {
        val pending = !drag.active
        drag.move(x, y, nowMs())
        moved = moved || drag.moved
        if (!drag.active) return
        if (pending) {
            startTrackLane = columnCamera.value
            startTrackRow = rail.value
        }
        lastInteraction = simTimeSec
        dragTrackLane = startTrackLane + drag.valueLane * LANE_PITCH
        dragTrackRow = startTrackRow - drag.valueRow * ROW_PITCH
        dragTrackActive = true
        columnCamera.reset(dragTrackLane)
        rail.reset(dragTrackRow)
        navigatePlaneLocked(
            columnCamera.value / LANE_PITCH + 2.0,
            (-rail.value - 2.17) / ROW_PITCH + 15.5,
        )
    }

    /** NativeScene::navigatePlane：沿途逐格切换主体，旧格留下归位卡片与脉冲。 */
    private fun navigatePlaneLocked(lane: Double, row: Double) {
        val goalLane = floor(lane + 0.5).toInt()
        val goalRow = floor(row + 0.5).toInt()
        val fromLane = actorLane
        val fromRow = actorRow
        if (goalLane == fromLane && goalRow == fromRow) return
        val steps = min(MAX_NAVIGATE_STEPS, max(abs(goalLane - fromLane), abs(goalRow - fromRow)))
        for (index in 1..steps) {
            val cellLane = floor(fromLane + (goalLane - fromLane).toDouble() * index / steps + 0.5).toInt()
            val cellRow = floor(fromRow + (goalRow - fromRow).toDouble() * index / steps + 0.5).toInt()
            if (cellLane != actorLane || cellRow != actorRow) {
                selectCellLocked(CellCoord(cellLane, cellRow), notify = true)
            }
        }
    }

    /** NativeScene::selectCell：复制旧主体为归位卡片、接管同格归位状态、发出脉冲。 */
    private fun selectCellLocked(cell: CellCoord, notify: Boolean) {
        val changed = cell.lane != actorLane || cell.row != actorRow
        if (changed && actorLift.value > 0.0001) {
            // 同一格只留一份归位：去掉旧格已有的副本，再追加本次副本
            returning.removeAll { it.cell.lane == actorLane && it.cell.row == actorRow }
            returning.add(
                ReturningActor(
                    id = nextActorId++,
                    cell = CellCoord(actorLane, actorRow),
                    lift = Spring(actorLift.value, actorLift.velocity),
                    rotationY = actorRotation,
                    returnY = if (actorRotation != 0.0) lastActorPos.y.toDouble() else null,
                    clarity = actorClarity,
                    returningFromDetail = actorLift.value > PREVIEW_LIFT,
                ),
            )
            while (returning.size > MAX_RETURNING) returning.removeAt(0)
            actorLift.reset(0.0)
        }
        actorLane = cell.lane
        actorRow = cell.row
        val column = columnAtLaneLocked(cell.lane)
        if (column != null) {
            activeKey = column.key
            column.focusRow = cell.row
        }
        if (!changed) return
        lastInteraction = simTimeSec
        decryption.select()
        actorRotation = 0.0
        actorReturnY = null
        val resumedIndex = returning.indexOfFirst { it.cell == cell }
        if (resumedIndex >= 0) {
            // 反向选中尚在归位的卡片：继续其真实抬升与角度
            val resumed = returning.removeAt(resumedIndex)
            actorLift.value = resumed.lift.value
            actorLift.velocity = resumed.lift.velocity
            actorRotation = resumed.rotationY
            actorReturnY = resumed.returnY
            decryption.select(resumed.clarity)
        }
        if (targetDetailMode) decryption.enter(false)
        pulseLocked(cell)
        targetRotation = 0.0
        if (notify) pendingCellChange = activeKey to selectedIndexLocked()
    }

    private fun pulseLocked(cell: CellCoord) {
        pulses.add(Pulse(cell, simTimeSec))
        while (pulses.size > MAX_PULSES) pulses.removeAt(0)
    }

    private fun actorPositionLocked(): Vec3 = Vec3(
        ((actorLane - 2) * LANE_PITCH - trackX).toFloat(),
        (actorBaseY + actorLift.value).toFloat(),
        ((actorRow - 15.5) * ROW_PITCH + trackZ).toFloat(),
    )

    private fun returningPositionLocked(actor: ReturningActor): Vec3 = Vec3(
        ((actor.cell.lane - 2) * LANE_PITCH - trackX).toFloat(),
        (-4.6 + fieldHeight(actor.cell.row.toDouble(), actor.cell.lane.toDouble()) + actor.lift.value).toFloat(),
        ((actor.cell.row - 15.5) * ROW_PITCH + trackZ).toFloat(),
    )

    /** NativeScene::dragProjection：当前帧下「移动一栏 / 一行」的屏幕位移。 */
    private fun dragProjectionLocked(): FloatArray {
        val center = Mat4.compose(lastActorPos, ry = actorRotation.toFloat())
            .transformPoint(Vec3(0f, 1.85f, 0f))
        val vp = lastProjection * lastView
        val lane = projectMotion(vp, center, Vec3(-LANE_PITCH, 0f, 0f))
        val row = projectMotion(vp, center, Vec3(0f, 0f, -ROW_PITCH))
        return floatArrayOf(lane.first, lane.second, row.first, row.second)
    }

    private fun projectMotion(vp: Mat4, center: Vec3, motion: Vec3): Pair<Float, Float> {
        val from = vp.transformPoint(center + motion * -0.5f)
        val to = vp.transformPoint(center + motion * 0.5f)
        return Pair(
            (to.x - from.x) * lastWidth / 2f,
            -(to.y - from.y) * lastHeight / 2f,
        )
    }

    /** NativeScene::visibleCells：由视锥反推可见格位范围，再逐格做视锥剔除。 */
    private fun visibleCellsLocked(aspect: Float, projection: Mat4, view: Mat4): List<CellCoord> {
        val candidate = Mat4.perspective(fovDeg, aspect, 5f, min(300.0, max(6.0, fogFar + 8.0)).toFloat())
        candidate.m[0] /= CANDIDATE_MARGIN
        candidate.m[5] /= CANDIDATE_MARGIN
        candidate.m[8] = projection.m[8]
        candidate.m[9] = projection.m[9]
        val matrix = candidate * view
        val frustum = Frustum(matrix)
        val inverse = matrix.inverse()
        val vertices = Array(8) { index ->
            inverse.transformPoint(
                Vec3(
                    if (index and 1 != 0) 1f else -1f,
                    if (index and 2 != 0) 1f else -1f,
                    if (index and 4 != 0) 1f else -1f,
                ),
            )
        }
        var minX = 1e30f
        var minY = 1e30f
        var minZ = 1e30f
        var maxX = -1e30f
        var maxY = -1e30f
        var maxZ = -1e30f
        fun include(point: Vec3) {
            minX = min(minX, point.x)
            minY = min(minY, point.y)
            minZ = min(minZ, point.z)
            maxX = max(maxX, point.x)
            maxY = max(maxY, point.y)
            maxZ = max(maxZ, point.z)
        }
        val yExtent = VIEW_Y_EXTENT
        for (vertex in vertices) {
            if (vertex.y >= -yExtent && vertex.y <= yExtent) include(vertex)
        }
        for (edge in FRUSTUM_EDGES) {
            val start = vertices[edge.first]
            val end = vertices[edge.second]
            val dy = end.y - start.y
            if (abs(dy) < 1e-9f) continue
            for (level in floatArrayOf(-yExtent, yExtent)) {
                val amount = (level - start.y) / dy
                if (amount >= 0f && amount <= 1f) include(start.lerp(end, amount))
            }
        }
        if (maxX < minX) return emptyList()

        val minLane = max(
            actorLane - MAX_VISIBLE_LANES,
            floor((minX - CARD_HALF_WIDTH + trackX) / LANE_PITCH + 2.0).toInt() - 1,
        )
        val maxLane = min(
            actorLane + MAX_VISIBLE_LANES,
            ceil((maxX + CARD_HALF_WIDTH + trackX) / LANE_PITCH + 2.0).toInt() + 1,
        )
        val minRow = max(
            actorRow - MAX_VISIBLE_ROWS,
            floor((minZ - 0.6 - trackZ) / ROW_PITCH + 15.5).toInt() - 2,
        )
        val maxRow = min(
            actorRow + MAX_VISIBLE_ROWS,
            ceil((maxZ + 0.6 - trackZ) / ROW_PITCH + 15.5).toInt() + 2,
        )
        val result = ArrayList<CellCoord>()
        for (lane in minLane..maxLane) {
            val x = ((lane - 2) * LANE_PITCH - trackX).toFloat()
            for (row in minRow..maxRow) {
                val z = ((row - 15.5) * ROW_PITCH + trackZ).toFloat()
                if (frustum.intersectsAabb(
                        Vec3(x - CARD_HALF_WIDTH, -yExtent, z - CARD_HALF_DEPTH),
                        Vec3(x + CARD_HALF_WIDTH, yExtent, z + CARD_HALF_DEPTH),
                    )
                ) {
                    result.add(CellCoord(lane, row))
                }
            }
        }
        return result
    }

    /** 屏幕点拾取：反投影射线与可见实例 + 主体 + 归位卡片的包围盒求最近交点。 */
    private fun pickLocked(x: Float, y: Float): CellCoord? {
        if (columns.isEmpty()) return null
        val inverse = (lastProjection * lastView).inverse()
        val direction = (
            inverse.transformPoint(
                Vec3(
                    x / lastWidth * 2f - 1f,
                    -(y / lastHeight * 2f - 1f),
                    0.5f,
                ),
            ) - lastEye
            ).normalized()
        var nearest = Float.MAX_VALUE
        var result: CellCoord? = null
        for (index in drawnCells.indices) {
            val distance = rayCard(drawnMatrices[index], lastEye, direction) ?: continue
            if (distance < nearest) {
                nearest = distance
                result = drawnCells[index]
            }
        }
        val actorHit = rayCard(lastActorModel, lastEye, direction)
        if (actorHit != null && actorHit < nearest) {
            nearest = actorHit
            result = CellCoord(actorLane, actorRow)
        }
        for (actor in returning) {
            val hit = rayCard(actor.model, lastEye, direction) ?: continue
            if (hit < nearest) {
                nearest = hit
                result = actor.cell
            }
        }
        return result
    }

    /** 卡片局部包围盒（-2.8..2.8, -0.3..4.1, -1.2..1.2）的射线求交，返回射线参数。 */
    private fun rayCard(model: Mat4, origin: Vec3, direction: Vec3): Float? {
        val inverse = model.inverse()
        val localOrigin = inverse.transformPoint(origin)
        val localDirection = inverse.transformDirection(direction)
        var low = -1e30f
        var high = 1e30f
        val starts = floatArrayOf(localOrigin.x, localOrigin.y, localOrigin.z)
        val dirs = floatArrayOf(localDirection.x, localDirection.y, localDirection.z)
        val mins = floatArrayOf(-CARD_HALF_WIDTH, CARD_BOTTOM, -CARD_HALF_DEPTH)
        val maxs = floatArrayOf(CARD_HALF_WIDTH, CARD_TOP, CARD_HALF_DEPTH)
        for (axis in 0..2) {
            if (abs(dirs[axis]) < 1e-8f) {
                if (starts[axis] < mins[axis] || starts[axis] > maxs[axis]) return null
                continue
            }
            var first = (mins[axis] - starts[axis]) / dirs[axis]
            var last = (maxs[axis] - starts[axis]) / dirs[axis]
            if (first > last) {
                val swap = first
                first = last
                last = swap
            }
            low = max(low, first)
            high = min(high, last)
        }
        if (low > high || high < 0f) return null
        return max(low, 0f)
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun smooth(value: Double): Double {
        val c = value.coerceIn(0.0, 1.0)
        return c * c * c * (10.0 + c * (-15.0 + 6.0 * c))
    }

    private fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * t

    private fun bell(v: Double, width: Double): Double = exp(-0.5 * (v / width) * (v / width))

    /** SceneMotion::settlingWave(distance, 26.56)。 */
    private fun settlingWave(distance: Double): Double {
        val age = 26.56 - 25.05 - abs(distance) * 0.065
        val envelope = max(-0.42, 2.15 - 0.17 * (sqrt(distance * distance + 1.0) - 1.0))
        val ring = if (age > 0) sin(age * 5.1) * exp(-age * 1.3) else 0.0
        return envelope * (smooth(age / 0.62) + 0.18 * ring * smooth(age / 0.16))
    }

    /** SceneMotion::archiveWave：开场扫描波。 */
    private fun archiveWave(row: Double, lane: Double, time: Double): Double {
        val elapsed = time - 22.0
        if (elapsed <= 0 || elapsed >= 4.35) return 0.0
        val phase = row + (lane - 2) * 0.65
        fun packet(distance: Double): Double = 2.5 * bell(distance, 3.8) - 0.58 * bell(distance - 6.0, 3.5)
        return smooth(elapsed / 0.32) * (
            packet(phase - (3.0 + elapsed * 19.0)) * (1.0 - smooth((elapsed - 2.15) / 0.65)) +
                packet(phase - (32.0 - (elapsed - 2.3) * 24.0)) * smooth((elapsed - 2.17) / 0.32) *
                (1.0 - smooth((elapsed - 3.5) / 0.85))
            )
    }

    /** SceneLifetime::returnAngleStep。 */
    private fun returnAngleStep(angle: Double, seconds: Double, reduced: Boolean): Double {
        if (seconds <= 0) return angle
        val next = angle * exp(-seconds * (if (reduced) RATE_REDUCED else RATE_RETURN_ANGLE))
        return if (abs(next) <= 0.001) 0.0 else next
    }

    /** SceneLifetime::returningLiftStep。 */
    private fun returningLiftStep(value: Double, seconds: Double, reduced: Boolean): Double {
        if (seconds <= 0) return value
        val next = value * exp(-seconds * (if (reduced) RATE_REDUCED else RATE_RETURN_LIFT))
        return if (abs(next) < CONVERGED) 0.0 else next
    }

    /**
     * NativeScene::field = SceneMotion::ArchiveField::sample（origin = 0，无俯瞰）+ 所在栏抬起。
     * 主体、归位卡片、实例卡与净空判定都走这里，保证同一栏的抬升一致。
     */
    private fun fieldHeight(row: Double, lane: Double): Double {
        val key = (lane.toLong() shl 32) or ((row * 2).toLong() and 0xFFFFFFFFL)
        fieldCache[key]?.let { return it }
        val height = archiveWave(row, lane, scanTime) * scanBlend
        val strength = 0.25 + 0.75 * bell(lane - laneFocus.value, 0.55)
        val breathing = (
            0.075 * sin(breathingPhase * 2.0 * PI / 8.0 + row * 0.3 - lane * 0.45) +
                0.027 * sin(breathingPhase * 2.0 * PI / 13.0 - row * 0.17 + lane * 0.3)
            ) * idleGain
        var ripple = 0.0
        if (!reducedMotion) {
            for (pulse in pulses) {
                val age = simTimeSec - pulse.time
                if (age < 0 || age > PULSE_LIFE) continue
                val distance = hypot(row - pulse.cell.row, (lane - pulse.cell.lane) * 2.2)
                val phase = distance - age * 8.0
                ripple += 0.8 * smooth(age / 0.2) * exp(-age * 1.15) * cos(phase * 0.58) * bell(phase, 3.4)
            }
        }
        val value = height + settlingWave(row - shoulder.value) * strength + breathing +
            ripple.coerceIn(-0.6, 0.6) * pulseGain + (laneLifts[lane.toInt()] ?: 0.0)
        fieldCache[key] = value
        return value
    }
}

/** SceneMotion::ease（顶层：ThemeWave 等嵌套类也要用）。 */
private fun ease(value: Double): Double {
    val c = value.coerceIn(0.0, 1.0)
    return c * c * (3.0 - 2.0 * c)
}
