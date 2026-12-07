package com.example.archaracters

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.filament.Skybox
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.TrackingState
import dev.romainguy.kotlin.math.Float3
import io.github.sceneview.Scene
import io.github.sceneview.ar.ARScene
import io.github.sceneview.ar.rememberARCameraNode
import io.github.sceneview.node.ModelNode
import io.github.sceneview.node.Node
import io.github.sceneview.rememberCameraNode
import io.github.sceneview.rememberCollisionSystem
import io.github.sceneview.rememberEngine
import io.github.sceneview.rememberModelLoader
import io.github.sceneview.rememberNodes
import io.github.sceneview.rememberView
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

private const val CREDIT = "برمجة وتصميم: محمد العمري  730215825"

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val characters by lazy { Characters.load(this) }
    private val translator = LabelTranslator()
    private val analyzer = SceneAnalyzer { en -> translator.translateAll(en) { ar -> onLabels(ar) } }

    // حالة الواجهة
    private var labels by mutableStateOf<List<String>>(emptyList())
    private var reply by mutableStateOf("")
    private var thinking by mutableStateOf(false)
    private var activeName by mutableStateOf<String?>(null)
    private var showSettings by mutableStateOf(false)

    private val histories = mutableMapOf<String, MutableList<Pair<String, String>>>()
    private val pets = mutableListOf<Pet>()
    private val petNodes = HashMap<Node, Pet>()
    private var arSupported = true
    private var shown = false
    private var installRequested = false
    private val seen = mutableSetOf<String>()
    private var lastAuto = 0L

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) showApp() else {
                Toast.makeText(this, "الكاميرا مطلوبة لتشغيل الواقع المعزز", Toast.LENGTH_LONG).show()
                finish()
            }
        }

    private val speechLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val text = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) sendUserMessage(text)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        prefs = getSharedPreferences("ar_prefs", MODE_PRIVATE)
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val r = tts?.setLanguage(Locale("ar"))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    Toast.makeText(this, "ثبّت بيانات الصوت العربي ثم أعد فتح التطبيق", Toast.LENGTH_LONG).show()
                    try { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) } catch (_: Exception) {}
                } else {
                    tts?.setSpeechRate(0.95f)
                    ttsReady = true
                }
            }
        }
        if (!hasCamera()) cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        if (!shown && hasCamera()) showApp()
    }

    // زاوية تدوير صورة الكاميرا لـ ML Kit حسب اتجاه الشاشة (يدعم الوضع الأفقي والأجهزة اللوحية)
    private val sensorOrientation: Int by lazy {
        try {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }
            id?.let { cm.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 90
        } catch (e: Exception) { 90 }
    }

    @Suppress("DEPRECATION")
    private fun imageRotation(): Int {
        val deg = when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - deg + 360) % 360
    }

    /** يلتقط الشاهد الحالي (الكاميرا + الشخصيات) ويحفظه في المعرض: Pictures/ARCharacters. */
    private fun savePhoto(done: () -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "التقاط الصور يحتاج أندرويد 10 أو أحدث", Toast.LENGTH_LONG).show()
            done()
            return
        }
        val v = window.decorView
        if (v.width <= 0 || v.height <= 0) { done(); return }
        val bmp = android.graphics.Bitmap.createBitmap(v.width, v.height, android.graphics.Bitmap.Config.ARGB_8888)
        android.view.PixelCopy.request(window, bmp, { result ->
            done()
            if (result != android.view.PixelCopy.SUCCESS) {
                Toast.makeText(this, "تعذّر التقاط الصورة", Toast.LENGTH_SHORT).show()
            } else {
                Thread {
                    try {
                        val values = android.content.ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, "AR_${System.currentTimeMillis()}.jpg")
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ARCharacters")
                        }
                        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) contentResolver.openOutputStream(uri)?.use {
                            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, it)
                        }
                        runOnUiThread { Toast.makeText(this, "📷 تم حفظ الصورة في المعرض", Toast.LENGTH_SHORT).show() }
                    } catch (e: Exception) {
                        Log.e("ARChars", "save photo failed", e)
                        runOnUiThread { Toast.makeText(this, "تعذّر حفظ الصورة", Toast.LENGTH_SHORT).show() }
                    }
                }.start()
            }
        }, Handler(Looper.getMainLooper()))
    }

    private fun haptic(strong: Boolean) {
        window.decorView.performHapticFeedback(
            if (strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK
        )
    }

    /** يقرأ ملف GLB إلى ByteBuffer مباشر (Direct) كما يتطلب Filament. */
    private fun readDirect(path: String): ByteBuffer {
        val bytes = assets.open(path).use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buf.put(bytes)
        buf.rewind()
        return buf
    }

    // ───────────── الذكاء والكلام ─────────────

    private fun speak(text: String) {
        if (ttsReady) tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "say")
    }

    private fun systemPrompt(name: String): String {
        val persona = characters.firstOrNull { it.name == name }?.persona ?: ""
        val scene = if (labels.isEmpty()) "غير معروف" else labels.joinToString("، ")
        return """
            اسمك: $name.
            $persona
            أنت شخصية افتراضية تظهر في الواقع المعزز عبر كاميرا هاتف المستخدم وتعيش في مكانه الحقيقي.
            الأشياء التي تراها الكاميرا الآن (من نظام تعرف آلي وقد يخطئ): $scene.
            تحدث دائماً باللغة العربية فقط، حتى لو كتب المستخدم بلغة أخرى، وافهم اللهجات العربية وردّ بلهجة قريبة من لهجة المستخدم أو بالفصحى المبسطة. استخدم جملاً قصيرة جداً (جملة أو جملتان) وبأسلوب طبيعي يصلح للنطق الصوتي، بلا رموز تعبيرية ولا تنسيق.
            إذا وصلتك رسالة تبدأ بـ [نظام] فهي ملاحظة آلية وليست من المستخدم، فعلّق عليها بعفوية.
        """.trimIndent()
    }

    private fun ask(name: String, text: String, auto: Boolean) {
        val key = prefs.getString("key", "").orEmpty()
        if (key.isBlank()) {
            if (auto) {
                val l = labels.firstOrNull()
                if (l != null) { reply = "$name: أرى $l"; speak("أرى $l") }
            } else {
                reply = "أضف مفتاح Claude API من الإعدادات ⚙ لأتمكن من الرد"
            }
            return
        }
        val hist = histories.getOrPut(name) { mutableListOf() }
        hist.add("user" to text)
        while (hist.size > 20) hist.removeAt(0)
        thinking = true
        lifecycleScope.launch {
            try {
                val answer = ClaudeClient.chat(key, systemPrompt(name), hist.toList())
                hist.add("assistant" to answer)
                reply = "$name: $answer"
                speak(answer)
            } catch (e: Exception) {
                if (hist.isNotEmpty()) hist.removeAt(hist.lastIndex)
                reply = "تعذر الاتصال: ${e.message}"
            }
            thinking = false
        }
    }

    private fun sendUserMessage(text: String) {
        val name = activeName
        if (name == null) {
            reply = "ضع شخصية في المكان أو المس واحدة لتتحدث معها"
            return
        }
        if (thinking) return
        ask(name, text, auto = false)
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدث الآن")
        }
        try { speechLauncher.launch(intent) } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "التعرف على الصوت غير متوفر، ثبّت تطبيق Google", Toast.LENGTH_LONG).show()
        }
    }

    // ───────────── تفاعل الشخصية مع الواقع (ML Kit) ─────────────

    private fun onLabels(new: List<String>) {
        labels = new
        val name = activeName ?: return
        if (!prefs.getBoolean("auto", true) || thinking) return
        val fresh = new.filter { it !in seen }
        seen.addAll(new)
        if (seen.size > 60) seen.clear()
        val now = SystemClock.elapsedRealtime()
        if (fresh.isNotEmpty() && now - lastAuto > 25_000) {
            lastAuto = now
            ask(name, "[نظام] ظهر أمامك الآن في الكاميرا: ${fresh.joinToString("، ")}. علّق بجملة قصيرة.", auto = true)
        }
    }

    private fun petOf(node: Node): Pet? {
        var n: Node? = node
        while (n != null) {
            petNodes[n]?.let { return it }
            n = n.parent
        }
        return null
    }

    // ───────────── الواجهة ─────────────

    @OptIn(ExperimentalComposeUiApi::class)
    private fun showApp() {
        if (shown) return
        // AR إن كان الجهاز يدعم ARCore، وإلا مسرح افتراضي ثلاثي الأبعاد (يعمل على كل الأجهزة)
        val api = ArCoreApk.getInstance()
        val availability = api.checkAvailability(this)
        if (availability.isTransient) {
            Handler(Looper.getMainLooper()).postDelayed({ showApp() }, 250)
            return
        }
        arSupported = when {
            availability == ArCoreApk.Availability.SUPPORTED_INSTALLED -> true
            availability.isSupported -> try {
                when (api.requestInstall(this, !installRequested)) {
                    ArCoreApk.InstallStatus.INSTALLED -> true
                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> { installRequested = true; return }
                }
            } catch (e: Exception) { false }
            else -> false
        }
        shown = true
        setContent {
            MaterialTheme {
              CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(Modifier.fillMaxSize()) {
                    val arMode = arSupported
                    val engine = rememberEngine()
                    val modelLoader = rememberModelLoader(engine)
                    val view = rememberView(engine)
                    val collisionSystem = rememberCollisionSystem(view)
                    val arCamera = if (arMode) rememberARCameraNode(engine) else null
                    val stageCamera = if (!arMode) rememberCameraNode(engine) {
                        position = Float3(0f, 1.0f, 2.6f)
                        rotation = Float3(-15f, 0f, 0f)
                    } else null
                    val camNode: Node = arCamera ?: stageCamera!!
                    val childNodes = rememberNodes()
                    var frame by remember { mutableStateOf<Frame?>(null) }
                    var trackingOk by remember { mutableStateOf(!arMode) }
                    var count by remember { mutableIntStateOf(0) }
                    var selected by remember { mutableStateOf(characters.firstOrNull()) }
                    var input by remember { mutableStateOf("") }
                    var vw by remember { mutableIntStateOf(1) }
                    var vh by remember { mutableIntStateOf(1) }
                    val density = LocalDensity.current.density
                    val skyDone = remember { booleanArrayOf(false) }
                    var hideUi by remember { mutableStateOf(false) }
                    val takePhoto: () -> Unit = {
                        hideUi = true   // صورة نظيفة بلا واجهة، مثل وضع التصوير في Jurassic World Alive
                        Handler(Looper.getMainLooper()).postDelayed({ savePhoto { hideUi = false } }, 250)
                    }

                    val rayAt: (Float, Float) -> Ray? = { x, y ->
                        view.camera?.let { screenRay(it, vw, vh, x, y) }
                    }
                    val groundAt: (Float, Float) -> Float3? = { x, y ->
                        if (arMode) {
                            frame?.hitTest(x, y)?.firstOrNull { h ->
                                val t = h.trackable
                                t is Plane && t.trackingState == TrackingState.TRACKING &&
                                    t.type == Plane.Type.HORIZONTAL_UPWARD_FACING &&
                                    t.isPoseInPolygon(h.hitPose)
                            }?.let { h ->
                                val p = h.hitPose.translation
                                Float3(p[0], p[1], p[2])
                            }
                        } else rayAt(x, y)?.let { intersectY(it, 0f) }
                    }

                    val spawn: (Float3) -> Unit = { p ->
                        val ch = selected
                        if (ch == null) {
                            Toast.makeText(this@MainActivity, "أضف ملفات GLB إلى assets/models", Toast.LENGTH_LONG).show()
                        } else {
                            // تحميل آمن: محاولة عادية ثم محاولة بـ Direct Buffer؛ وإن فشلتا لا ينهار التطبيق
                            val instance = try {
                                modelLoader.createModelInstance("models/${ch.file}")
                            } catch (e1: Throwable) {
                                Log.e("ARChars", "asset load failed for ${ch.file}", e1)
                                try {
                                    modelLoader.createModelInstance(readDirect("models/${ch.file}"))
                                } catch (e2: Throwable) {
                                    Log.e("ARChars", "buffer load failed for ${ch.file}", e2)
                                    null
                                }
                            }
                            if (instance == null) {
                                reply = "تعذر تحميل ملف ${ch.file}. الملف غير صالح لـ Filament، راجع Logcat بالوسم ARChars"
                                Toast.makeText(this@MainActivity, reply, Toast.LENGTH_LONG).show()
                            } else {
                                val model = ModelNode(modelInstance = instance, scaleToUnits = 0.6f)
                                val root = Node(engine = engine)
                                root.position = p
                                root.addChildNode(model)
                                val pet = Pet(ch.name, root, model, p)
                                pet.anims = try { instance.animator.animationCount } catch (_: Throwable) { 0 }
                                pet.applyAnim(0)
                                pets += pet
                                petNodes[root] = pet
                                petNodes[model] = pet
                                childNodes += root
                                count++
                                activeName = ch.name
                                ask(ch.name, "[نظام] ظهرتَ للتو أمام المستخدم في غرفته. رحّب به بجملة قصيرة.", auto = true)
                                if (prefs.getString("key", "").isNullOrBlank()) {
                                    reply = "${ch.name}: مرحباً بك!"
                                    speak("مرحباً بك!")
                                }
                            }
                        }
                    }

                    val interaction = remember {
                        PetInteraction(
                            pets = pets,
                            density = density,
                            ray = rayAt,
                            hit = { x, y -> collisionSystem.hitTest(x, y).firstOrNull()?.node },
                            petOf = { n -> petOf(n) },
                            groundAt = groundAt,
                            camPos = { camNode.worldPosition },
                            spawn = spawn,
                            haptic = { strong -> haptic(strong) },
                            say = { pet, t -> activeName = pet.name; reply = "${pet.name}: $t"; speak(t) },
                            talk = { pet -> activeName = pet.name; reply = "أنت تتحدث الآن مع ${pet.name}" }
                        )
                    }

                    if (arMode) {
                        ARScene(
                            modifier = Modifier.fillMaxSize(),
                            childNodes = childNodes,
                            engine = engine,
                            view = view,
                            modelLoader = modelLoader,
                            collisionSystem = collisionSystem,
                            cameraNode = arCamera!!,
                            sessionConfiguration = { session, config ->
                                config.depthMode =
                                    if (session.isDepthModeSupported(Config.DepthMode.AUTOMATIC))
                                        Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
                                config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
                                config.lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
                            },
                            onSessionUpdated = { _, updated ->
                                frame = updated
                                trackingOk = updated.camera.trackingState == TrackingState.TRACKING
                                if (trackingOk) analyzer.analyze(updated, imageRotation())
                                interaction.update()
                            }
                        )
                    } else {
                        Scene(
                            modifier = Modifier.fillMaxSize(),
                            childNodes = childNodes,
                            engine = engine,
                            view = view,
                            modelLoader = modelLoader,
                            collisionSystem = collisionSystem,
                            cameraNode = stageCamera!!,
                            onFrame = {
                                if (!skyDone[0]) {
                                    view.scene?.skybox = Skybox.Builder().color(0.10f, 0.13f, 0.22f, 1f).build(engine)
                                    skyDone[0] = true
                                }
                                interaction.update()
                            }
                        )
                    }

                    // طبقة اللمس: كل أصابعك في نفس اللحظة (إمساك، تحسّس، رفع، وضع)
                    Box(
                        Modifier
                            .fillMaxSize()
                            .onSizeChanged { vw = it.width; vh = it.height }
                            .pointerInteropFilter { interaction.onTouch(it) }
                    )

                    // الشريط العلوي: الحالة + الأشياء المكتشفة + الإعدادات
                    Row(
                        Modifier
                            .alpha(if (hideUi) 0f else 1f)
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(12.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                                Text(
                                    when {
                                        !arMode -> "وضع المسرح الافتراضي: المس الأرضية لوضع شخصية ($count)"
                                        !trackingOk -> "حرّك الهاتف ببطء لاكتشاف الأسطح..."
                                        else -> "المس سطحاً لوضع شخصية ($count)"
                                    }
                                )
                                if (count > 0)
                                    Text(
                                        "المس: تقفز وتدور • مرّر: تحسّس • اضغط مطولاً: امسك • إصبع ثانٍ: ارفع • 📷 صوّر",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                if (labels.isNotEmpty())
                                    Text("👁 ${labels.joinToString("، ")}", style = MaterialTheme.typography.bodySmall)
                                Text(CREDIT, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Button(onClick = takePhoto) { Text("📷") }
                        Button(onClick = { showSettings = true }) { Text("⚙") }
                    }

                    // الشريط السفلي: اختيار الشخصية + الرد + المحادثة
                    Column(
                        Modifier
                            .alpha(if (hideUi) 0f else 1f)
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .imePadding()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (thinking || reply.isNotBlank()) {
                            Surface(
                                shape = MaterialTheme.shapes.large,
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                            ) {
                                Text(
                                    if (thinking) "..." else reply,
                                    modifier = Modifier.padding(12.dp).fillMaxWidth()
                                )
                            }
                        }

                        if (characters.size > 1) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(characters) { c ->
                                    if (c == selected) Button(onClick = { selected = c }) { Text(c.name) }
                                    else OutlinedButton(
                                        onClick = { selected = c },
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                                        )
                                    ) { Text(c.name) }
                                }
                            }
                        }

                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)
                        ) {
                            Row(
                                Modifier.padding(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                OutlinedTextField(
                                    value = input,
                                    onValueChange = { input = it },
                                    modifier = Modifier.weight(1f),
                                    placeholder = {
                                        Text(activeName?.let { "تحدث مع $it..." } ?: "ضع شخصية أولاً")
                                    },
                                    singleLine = true
                                )
                                TextButton(onClick = { startVoiceInput() }) { Text("🎤") }
                                Button(onClick = {
                                    val t = input.trim()
                                    if (t.isNotEmpty()) { input = ""; sendUserMessage(t) }
                                }) { Text("إرسال") }
                            }
                        }

                        if (count > 0) {
                            OutlinedButton(
                                onClick = {
                                    childNodes.clear(); petNodes.clear(); pets.clear()
                                    count = 0; activeName = null; reply = ""
                                },
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                                )
                            ) { Text("مسح كل الشخصيات") }
                        }
                    }

                    if (showSettings) SettingsDialog()
                }
              }
            }
        }
    }

    @Composable
    private fun SettingsDialog() {
        var key by remember { mutableStateOf(prefs.getString("key", "").orEmpty()) }
        var auto by remember { mutableStateOf(prefs.getBoolean("auto", true)) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("الإعدادات") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = key,
                        onValueChange = { key = it },
                        label = { Text("مفتاح Claude API") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("تعليق الشخصية تلقائياً على ما تراه الكاميرا", Modifier.weight(1f))
                        Switch(checked = auto, onCheckedChange = { auto = it })
                    }
                    Text(CREDIT, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    prefs.edit().putString("key", key.trim()).putBoolean("auto", auto).apply()
                    showSettings = false
                }) { Text("حفظ") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("إلغاء") } }
        )
    }

    override fun onDestroy() {
        tts?.shutdown()
        analyzer.close()
        translator.close()
        super.onDestroy()
    }
}