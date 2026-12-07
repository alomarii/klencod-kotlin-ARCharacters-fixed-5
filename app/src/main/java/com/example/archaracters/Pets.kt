package com.example.archaracters

import android.os.SystemClock
import android.view.MotionEvent
import com.google.android.filament.Camera
import dev.romainguy.kotlin.math.Float3
import dev.romainguy.kotlin.math.Float4
import dev.romainguy.kotlin.math.Mat4
import dev.romainguy.kotlin.math.inverse
import io.github.sceneview.node.ModelNode
import io.github.sceneview.node.Node
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** شعاع من الشاشة إلى العالم: (نقطة على الشعاع، الاتجاه المُطبَّع). */
typealias Ray = Pair<Float3, Float3>

/** يحوّل نقطة لمس (بكسل) إلى شعاع في العالم باستخدام مصفوفات كاميرا Filament (يعمل في وضع AR وغيره). */
fun screenRay(camera: Camera, w: Int, h: Int, x: Float, y: Float): Ray? {
    if (w <= 0 || h <= 0) return null
    val proj = DoubleArray(16)
    camera.getProjectionMatrix(proj)
    val model = FloatArray(16)
    camera.getModelMatrix(model)
    val invP = inverse(Mat4.of(*FloatArray(16) { proj[it].toFloat() }))
    val m = Mat4.of(*model)
    val nx = 2f * x / w - 1f
    val ny = 1f - 2f * y / h
    fun at(z: Float): Float3 {
        val c = invP * Float4(nx, ny, z, 1f)
        if (abs(c.w) < 1e-9f) return Float3(0f, 0f, 0f)
        val v = m * Float4(c.x / c.w, c.y / c.w, c.z / c.w, 1f)
        return Float3(v.x, v.y, v.z)
    }
    // نقطتان داخل مجال الرؤية تعطيان اتجاه الشعاع مهما كان نطاق العمق
    val a = at(0.3f)
    val b = at(0.7f)
    val dx = b.x - a.x
    val dy = b.y - a.y
    val dz = b.z - a.z
    val len = sqrt(dx * dx + dy * dy + dz * dz)
    if (len < 1e-9f) return null
    return Pair(a, Float3(dx / len, dy / len, dz / len))
}

/** تقاطع الشعاع مع مستوى أفقي ارتفاعه planeY. */
fun intersectY(ray: Ray, planeY: Float): Float3? {
    val (o, d) = ray
    if (abs(d.y) < 1e-4f) return null
    val t = (planeY - o.y) / d.y
    if (t <= 0f || t > 15f) return null
    return Float3(o.x + d.x * t, planeY, o.z + d.z * t)
}

/** شخصية موضوعة في المشهد مع حالتها الفيزيائية والحركية. */
class Pet(val name: String, val root: Node, val model: ModelNode, start: Float3) {
    val baseScale: Float3 = model.scale
    val groundY = start.y
    var x = start.x
    var z = start.z
    var tx = start.x
    var tz = start.z
    var height = 0f          // الارتفاع فوق السطح (متر)
    var targetHeight = 0f
    var vy = 0f
    var heldBy = -1          // رقم الإصبع الذي يمسكها، أو -1
    var yaw = 0f
    var attention = 0f       // ثوانٍ تبقى فيها تنظر إلى المستخدم
    var squash = 0f
    var phase = 0f
    var lastSpeak = 0L
    var announcedHigh = false
    var homeX = start.x      // مركز تجوالها
    var homeZ = start.z
    var wx = start.x         // هدف المشي الحالي
    var wz = start.z
    var walking = false
    var stateT = 1.5f        // ثوانٍ حتى القرار التالي (مشي/وقوف)
    var walkPhase = 0f
    var reactT = 0f          // مدة حركة رد الفعل (قفزة ودوران)

    var anims = 0            // عدد الرسوم المتحركة في النموذج
    var curAnim = -1

    /** يبدّل الرسم: 0 وقوف، 1 مشي، 2 رد فعل (لنماذج فيها 3 رسوم على الأقل؛ وإلا تُشغَّل الأولى فقط). */
    fun applyAnim(idx: Int) {
        if (anims <= 0) return
        val target = if (anims >= 3) idx else 0
        if (target == curAnim) return
        try {
            for (i in 0 until anims) if (i != target) model.stopAnimation(i)
            model.playAnimation(target, loop = target != 2)
        } catch (_: Throwable) {}
        curAnim = target
    }

    /** رد فعل واضح عند اللمس: قفزة مع دوران كامل. */
    fun react() {
        reactT = 0.9f
        walking = false
        poke(0.3f)
    }

    /** اهتزاز مرن (انضغاط/تمدد) يعطي إحساس الليونة عند اللمس. */
    fun poke(amount: Float) {
        squash = max(squash, amount)
        phase = 0f
    }
}

/**
 * التفاعل باللمس المتعدد:
 *  - لمسة قصيرة على شخصية: تتفاعل وتلتفت إليك وتصبح هي من تتحدث معها.
 *  - تمرير الإصبع فوقها: تحسّس/تدليل، تستجيب بكل لمسة (اهتزاز + صوت + اهتزاز هاتف).
 *  - ضغط مطوّل ثابت: تمسكها فترتفع قليلاً وتتبع إصبعك.
 *  - إصبع آخر على مساحة فارغة وهي ممسوكة: اسحب لأعلى/لأسفل لرفعها أو خفضها.
 *  - ترك الإصبع: تسقط بفيزياء ارتداد.
 *  - كل إصبع يتحكم بشخصية مختلفة في اللحظة نفسها.
 *  - لمسة قصيرة على مكان فارغ: وضع شخصية جديدة.
 */
class PetInteraction(
    private val pets: List<Pet>,
    private val density: Float,
    private val ray: (Float, Float) -> Ray?,
    private val hit: (Float, Float) -> Node?,
    private val petOf: (Node) -> Pet?,
    private val groundAt: (Float, Float) -> Float3?,
    private val camPos: () -> Float3,
    private val spawn: (Float3) -> Unit,
    private val haptic: (Boolean) -> Unit,
    private val say: (Pet, String) -> Unit,
    private val talk: (Pet) -> Unit,
) {
    private enum class Mode { PENDING, PETTING, HELD, LIFTER, EMPTY, DEAD }

    private class Ptr(
        val id: Int, val downX: Float, val downY: Float, val downT: Long,
        var pet: Pet?, var mode: Mode
    ) {
        var lastX = downX
        var lastY = downY
        var strokeAcc = 0f
        var offX = 0f
        var offZ = 0f
    }

    private val ptrs = HashMap<Int, Ptr>()
    private var lastT = SystemClock.elapsedRealtime()
    private var lastAnySpeak = 0L
    private val rnd = java.util.Random()

    private companion object {
        const val HOLD_MS = 260L
        val TOUCH = listOf("أوه! لمستني!", "مرحباً! أحسست بيدك.", "هيه، أنا هنا!")
        val STROKE = listOf("هههه، هذا يدغدغني!", "ممم، هذا لطيف!", "لا تتوقف، أحب هذا!")
        val GRAB = listOf("آه! أمسكتني!", "ارفعني عالياً!", "أنا بين يديك!")
        val HIGH = listOf("واو! أنا أطير!", "المنظر جميل من هنا!")
        val DROP = listOf("آخ! على مهلك!", "هبوط ناعم!", "هههه، مرة أخرى!")
    }

    private fun chat(p: Pet, list: List<String>) {
        val now = SystemClock.elapsedRealtime()
        if (now - p.lastSpeak < 4000 || now - lastAnySpeak < 2000) return
        p.lastSpeak = now
        lastAnySpeak = now
        say(p, list[rnd.nextInt(list.size)])
    }

    // ───────── أحداث اللمس ─────────

    fun onTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                down(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                move(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                up(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_CANCEL -> ptrs.keys.toList().forEach { cancel(it) }
        }
        return true
    }

    private fun down(id: Int, x: Float, y: Float) {
        val pet = hit(x, y)?.let(petOf)
        val now = SystemClock.elapsedRealtime()
        val p = Ptr(id, x, y, now, null, Mode.EMPTY)
        when {
            pet != null && pet.heldBy < 0 -> {
                p.pet = pet
                p.mode = Mode.PENDING
                pet.attention = 3f
                pet.poke(0.12f)   // تحسّس فوري: تتجاوب بمجرد لمسها
                haptic(false)
            }
            pet != null -> p.mode = Mode.DEAD // ممسوكة بإصبع آخر
            else -> {
                val held = ptrs.values.lastOrNull { it.mode == Mode.HELD }
                if (held != null) { p.mode = Mode.LIFTER; p.pet = held.pet }
            }
        }
        ptrs[id] = p
    }

    private fun move(id: Int, x: Float, y: Float) {
        val p = ptrs[id] ?: return
        when (p.mode) {
            Mode.PENDING -> if (hypot(x - p.downX, y - p.downY) > 14f * density) p.mode = Mode.PETTING
            Mode.PETTING -> {
                val under = hit(x, y)?.let(petOf)
                if (under !== p.pet) { p.mode = Mode.DEAD } else {
                    p.strokeAcc += hypot(x - p.lastX, y - p.lastY)
                    if (p.strokeAcc > 36f * density) {
                        p.strokeAcc = 0f
                        under?.attention = 3f
                        under?.poke(0.1f)
                        haptic(false)
                        under?.let { chat(it, STROKE) }
                    }
                }
            }
            Mode.HELD -> dragTo(p, x, y)
            Mode.LIFTER -> {
                val pet = p.pet
                if (pet == null || pet.heldBy < 0) p.mode = Mode.DEAD else {
                    val dy = (p.lastY - y) / density
                    pet.targetHeight = (pet.targetHeight + dy / 220f).coerceIn(0.05f, 1.3f)
                }
            }
            else -> {}
        }
        p.lastX = x
        p.lastY = y
    }

    private fun up(id: Int, x: Float, y: Float) {
        val p = ptrs.remove(id) ?: return
        val dt = SystemClock.elapsedRealtime() - p.downT
        when (p.mode) {
            Mode.HELD -> release(p.pet)
            Mode.PENDING -> p.pet?.let { if (dt < HOLD_MS) { it.react(); talk(it); chat(it, TOUCH) } }
            Mode.EMPTY -> if (dt < 300 && hypot(x - p.downX, y - p.downY) < 20f * density) {
                groundAt(x, y)?.let(spawn)
            }
            else -> {}
        }
    }

    private fun cancel(id: Int) {
        val p = ptrs.remove(id) ?: return
        if (p.mode == Mode.HELD) release(p.pet)
    }

    private fun grab(p: Ptr) {
        val pet = p.pet ?: return
        pet.heldBy = p.id
        p.mode = Mode.HELD
        pet.targetHeight = max(0.15f, pet.height)
        pet.vy = 0f
        val g = ray(p.lastX, p.lastY)?.let { intersectY(it, pet.groundY + pet.targetHeight) }
        p.offX = if (g != null) pet.x - g.x else 0f
        p.offZ = if (g != null) pet.z - g.z else 0f
        pet.tx = pet.x
        pet.tz = pet.z
        pet.poke(0.25f)
        haptic(true)
        chat(pet, GRAB)
    }

    private fun release(pet: Pet?) {
        pet ?: return
        pet.heldBy = -1
        pet.homeX = pet.x   // تتجوّل حول المكان الذي وضعتها فيه
        pet.homeZ = pet.z
        pet.walking = false
        pet.targetHeight = 0f
        pet.vy = 0f
        pet.poke(0.15f)
        chat(pet, DROP)
    }

    private fun dragTo(p: Ptr, x: Float, y: Float) {
        val pet = p.pet ?: return
        val g = ray(x, y)?.let { intersectY(it, pet.groundY + pet.targetHeight) } ?: return
        val c = camPos()
        if (hypot(g.x - c.x, g.z - c.z) > 8f) return
        pet.tx = g.x + p.offX
        pet.tz = g.z + p.offZ
    }

    // ───────── كل إطار: الإمساك المطوّل + الحركة والفيزياء ─────────

    fun update() {
        val now = SystemClock.elapsedRealtime()
        val dt = ((now - lastT) / 1000f).coerceIn(0.001f, 0.05f)
        lastT = now
        for (p in ptrs.values.toList()) {
            if (p.mode == Mode.PENDING && now - p.downT >= HOLD_MS) grab(p)
        }
        val cam = camPos()
        for (pet in pets) step(pet, dt, cam, now)
    }

    private fun step(pet: Pet, dt: Float, cam: Float3, now: Long) {
        val held = pet.heldBy >= 0
        if (held) {
            pet.height += (pet.targetHeight - pet.height) * min(1f, dt * 14f)
            val k = min(1f, dt * 16f)
            pet.x += (pet.tx - pet.x) * k
            pet.z += (pet.tz - pet.z) * k
            pet.attention = 3f
            if (!pet.announcedHigh && pet.height > 0.6f) { pet.announcedHigh = true; chat(pet, HIGH) }
            if (pet.height < 0.4f) pet.announcedHigh = false
        } else {
            pet.attention = max(0f, pet.attention - dt)
            if (pet.height > 0f || pet.vy != 0f) {
                pet.vy -= 9.8f * dt
                pet.height += pet.vy * dt
                if (pet.height <= 0f) {
                    val impact = -pet.vy
                    pet.height = 0f
                    if (impact > 1.0f) {
                        pet.vy = impact * 0.3f
                        pet.poke(min(0.4f, impact * 0.12f))
                        haptic(false)
                    } else pet.vy = 0f
                }
            }
            // فضول: إن اقتربتَ منها تلتفت إليك وتتوقف
            if (hypot(cam.x - pet.x, cam.z - pet.z) < 1.2f) pet.attention = max(pet.attention, 0.5f)
        }

        // ───── حركة ذاتية: تتجوّل وتقف وتنظر حولها ─────
        var moved = false
        if (!held && pet.height <= 0f && pet.vy == 0f && pet.reactT <= 0f) {
            if (pet.attention > 0f) {
                pet.walking = false
            } else if (pet.walking) {
                val dx = pet.wx - pet.x
                val dz = pet.wz - pet.z
                val dist = hypot(dx, dz)
                if (dist < 0.04f) {
                    pet.walking = false
                    pet.stateT = 1.5f + rnd.nextFloat() * 3f
                } else {
                    val stepLen = min(0.3f * dt, dist)   // سرعة 0.3 م/ث
                    pet.x += dx / dist * stepLen
                    pet.z += dz / dist * stepLen
                    pet.tx = pet.x
                    pet.tz = pet.z
                    pet.walkPhase += dt * 9f
                    moved = true
                    val target = Math.toDegrees(atan2(dx.toDouble(), dz.toDouble())).toFloat()
                    val d = ((target - pet.yaw + 540f) % 360f) - 180f
                    pet.yaw += d * min(1f, dt * 6f)
                }
            } else {
                pet.stateT -= dt
                if (pet.stateT <= 0f) {
                    val a = rnd.nextFloat() * 6.2832f
                    val r = 0.3f + rnd.nextFloat() * 0.8f
                    pet.wx = pet.homeX + cos(a) * r
                    pet.wz = pet.homeZ + sin(a) * r
                    pet.walking = true
                }
            }
        }

        // ───── رد فعل اللمس: قفزة ودوران ─────
        var jump = 0f
        var spin = 0f
        val reacting = pet.reactT > 0f
        pet.applyAnim(if (reacting) 2 else if (moved) 1 else 0)
        if (pet.reactT > 0f) {
            pet.reactT -= dt
            val t = (1f - pet.reactT / 0.9f).coerceIn(0f, 1f)
            jump = sin(Math.PI.toFloat() * t) * 0.25f
            spin = 360f * t
        }

        pet.phase += dt * 30f
        pet.squash *= max(0f, 1f - dt * 4f)
        val s = pet.squash * sin(pet.phase) + 0.015f * sin(now / 1000f * 2.2f) // تنفّس خفيف
        if (pet.attention > 0f && !moved) {
            val target = Math.toDegrees(atan2((cam.x - pet.x).toDouble(), (cam.z - pet.z).toDouble())).toFloat()
            val d = ((target - pet.yaw + 540f) % 360f) - 180f
            pet.yaw += d * min(1f, dt * 8f)
        }
        val proc = pet.anims < 3   // بلا رسوم مدمجة: حركة مشي برمجية
        val bob = if (moved && proc) abs(sin(pet.walkPhase)) * 0.03f else 0f
        val sway = if (moved && proc) 4f * sin(pet.walkPhase) else 0f
        val lean = if (moved && proc) 4f else 0f
        val wobble = if (held) 5f * sin(now / 1000f * 5f) else 0f
        pet.root.position = Float3(pet.x, pet.groundY + pet.height + jump + bob, pet.z)
        pet.model.rotation = Float3(lean, pet.yaw + spin, sway + wobble)
        pet.model.scale = Float3(
            pet.baseScale.x * (1f - 0.5f * s),
            pet.baseScale.y * (1f + s),
            pet.baseScale.z * (1f - 0.5f * s)
        )
    }
}
