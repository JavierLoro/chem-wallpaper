package dev.jlc.chemwallpaper

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.ExifInterface
import android.net.Uri
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Puente JNI. Todas las llamadas se hacen bajo [Prefs.engineLock]. */
object NativeEngine {
    init { System.loadLibrary("chemengine") }

    external fun init(w: Float, h: Float, density: Float)
    external fun destroy()
    external fun step(dt: Float)
    external fun tap(x: Float, y: Float)
    external fun dragStart(x: Float, y: Float): Boolean
    external fun dragMove(x: Float, y: Float)
    external fun dragEnd()
    external fun shake()
    external fun setDragAlwaysReacts(v: Boolean)
    external fun particleCount(): Int
    external fun getParticles(out: FloatArray): Int
    external fun getEffects(out: FloatArray): Int
    /** Devuelve el tipo de cinemática activa (0 = ninguna) y rellena [out]. */
    external fun getCine(out: FloatArray): Int
}

/** Preferencias compartidas entre la Activity de ajustes y el servicio. */
object Prefs {
    const val FILE = "chem_prefs"
    const val KEY_STYLE = "molecule_style"          // "circles" | "bonds"
    const val KEY_DRAG_REACTS = "drag_always_reacts"
    /** URI (SAF, con permiso persistente) de la imagen de fondo; null = color. */
    const val KEY_BG_IMAGE = "bg_image_uri"
    const val STYLE_CIRCLES = "circles"
    const val STYLE_BONDS = "bonds"

    /** Táctil (hilo UI) y simulación (hilo de render) comparten el motor. */
    val engineLock = Any()

    fun get(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

// ── Datos de especies (el orden coincide con enum Species en engine.cpp) ──
object Chem {
    val LABELS = arrayOf(
        "H", "O", "C", "N", "Na", "Cl",
        "H\u2082", "O\u2082", "N\u2082", "CO", "CH\u2082", "NH\u2082",
        "H\u2082O", "H\u2082O\u2082", "CO\u2082", "NaCl", "CH\u2084", "NH\u2083", "HCl"
    )
    val COLORS = intArrayOf(
        0xFFE8E8E8.toInt(), 0xFFFF4D4D.toInt(), 0xFF8A8A8A.toInt(),
        0xFF4D79FF.toInt(), 0xFFFFB84D.toInt(), 0xFF4DFF88.toInt(),
        0xFFF5F5F5.toInt(), 0xFFFF6B6B.toInt(), 0xFF7396FF.toInt(),
        0xFFB08A8A.toInt(), 0xFFA8B0A0.toInt(), 0xFF8FA8E8.toInt(),
        0xFF66CCFF.toInt(), 0xFFFFCCCC.toInt(), 0xFFC9A3A3.toInt(),
        0xFFFFE9C9.toInt(), 0xFFC8E6B0.toInt(), 0xFFA3C2FF.toInt(),
        0xFFB8FFC9.toInt()
    )
    const val BG_COLOR = 0xFF0B1020.toInt()

    /** Velo sobre la imagen de fondo: sin él, las fórmulas y los efectos
     *  (tonos claros) se pierden sobre fotos claras. ~47% de negro. */
    const val BG_SCRIM = 0x78000000

    // Estructuras para el modo "enlaces": átomos con offsets relativos al
    // radio de la molécula, y enlaces entre índices de átomos.
    // Atom: species del elemento (para su color), dx, dy en unidades de r,
    // rScale: radio del sub-átomo relativo a r.
    class Atom(val species: Int, val dx: Float, val dy: Float, val rScale: Float)
    class Bond(val a: Int, val b: Int, val order: Int = 1)
    class Structure(val atoms: Array<Atom>, val bonds: Array<Bond>)

    private const val H = 0; private const val O = 1; private const val C = 2
    private const val N = 3; private const val NA = 4; private const val CL = 5

    /** null → especie atómica, se dibuja como círculo simple siempre. */
    val STRUCTURES: Array<Structure?> = arrayOf(
        null, null, null, null, null, null,                      // H O C N Na Cl
        Structure(  // H2
            arrayOf(Atom(H, -.55f, 0f, .5f), Atom(H, .55f, 0f, .5f)),
            arrayOf(Bond(0, 1))
        ),
        Structure(  // O2
            arrayOf(Atom(O, -.5f, 0f, .55f), Atom(O, .5f, 0f, .55f)),
            arrayOf(Bond(0, 1, 2))
        ),
        Structure(  // N2
            arrayOf(Atom(N, -.5f, 0f, .55f), Atom(N, .5f, 0f, .55f)),
            arrayOf(Bond(0, 1, 3))
        ),
        Structure(  // CO
            arrayOf(Atom(C, -.5f, 0f, .55f), Atom(O, .5f, 0f, .55f)),
            arrayOf(Bond(0, 1, 3))
        ),
        Structure(  // CH2
            arrayOf(Atom(C, 0f, .1f, .55f),
                    Atom(H, -.7f, -.5f, .35f), Atom(H, .7f, -.5f, .35f)),
            arrayOf(Bond(0, 1), Bond(0, 2))
        ),
        Structure(  // NH2
            arrayOf(Atom(N, 0f, .1f, .55f),
                    Atom(H, -.7f, -.5f, .35f), Atom(H, .7f, -.5f, .35f)),
            arrayOf(Bond(0, 1), Bond(0, 2))
        ),
        Structure(  // H2O — la clásica "Mickey"
            arrayOf(Atom(O, 0f, .12f, .6f),
                    Atom(H, -.65f, -.5f, .35f), Atom(H, .65f, -.5f, .35f)),
            arrayOf(Bond(0, 1), Bond(0, 2))
        ),
        Structure(  // H2O2 — zigzag H-O-O-H
            arrayOf(Atom(O, -.35f, .1f, .5f), Atom(O, .35f, -.1f, .5f),
                    Atom(H, -.85f, -.4f, .3f), Atom(H, .85f, .4f, .3f)),
            arrayOf(Bond(2, 0), Bond(0, 1), Bond(1, 3))
        ),
        Structure(  // CO2 — lineal O=C=O
            arrayOf(Atom(C, 0f, 0f, .5f),
                    Atom(O, -.85f, 0f, .5f), Atom(O, .85f, 0f, .5f)),
            arrayOf(Bond(0, 1, 2), Bond(0, 2, 2))
        ),
        Structure(  // NaCl — iónico, sin enlace covalente: se dibujan pegados
            arrayOf(Atom(NA, -.45f, 0f, .55f), Atom(CL, .5f, 0f, .6f)),
            arrayOf()
        ),
        Structure(  // CH4 — proyección en cruz
            arrayOf(Atom(C, 0f, 0f, .5f),
                    Atom(H, 0f, -.85f, .3f), Atom(H, .8f, .35f, .3f),
                    Atom(H, -.8f, .35f, .3f), Atom(H, 0f, .85f, .3f)),
            arrayOf(Bond(0, 1), Bond(0, 2), Bond(0, 3), Bond(0, 4))
        ),
        Structure(  // NH3
            arrayOf(Atom(N, 0f, .1f, .55f),
                    Atom(H, 0f, -.8f, .3f), Atom(H, -.75f, .5f, .3f),
                    Atom(H, .75f, .5f, .3f)),
            arrayOf(Bond(0, 1), Bond(0, 2), Bond(0, 3))
        ),
        Structure(  // HCl
            arrayOf(Atom(H, -.7f, 0f, .35f), Atom(CL, .25f, 0f, .6f)),
            arrayOf(Bond(0, 1))
        ),
    )
}

class ChemWallpaperService : WallpaperService() {

    companion object {
        const val MAX_PARTICLES = 150
        const val MAX_EFFECTS = 64
        const val P_STRIDE = 8   // x, y, r, species, born01, fade01, dragged, age
        const val FX_STRIDE = 5  // type, x, y, progress01, species
        const val CINE_STRIDE = 5 // kind, x, y, focus01, holeR(px)

        const val SHAKE_THRESHOLD = 25f
        const val SHAKE_COOLDOWN_MS = 1500L
        const val IDLE_FPS = 20
        const val ACTIVE_FPS = 60
    }

    override fun onCreateEngine(): Engine = ChemEngine()

    inner class ChemEngine : Engine(), SensorEventListener,
        SharedPreferences.OnSharedPreferenceChangeListener {

        private var renderThread: Thread? = null
        @Volatile private var running = false
        private var surfaceReady = false

        @Volatile private var bondStyle = false

        private val particleBuf = FloatArray(MAX_PARTICLES * P_STRIDE)
        private val effectBuf = FloatArray(MAX_EFFECTS * FX_STRIDE)
        private val cineBuf = FloatArray(CINE_STRIDE)
        private var cineKind = 0

        private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val bondPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            color = 0xFFDDE4F5.toInt()
        }
        private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 255, 255, 255)
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val boomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dragPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xE6FFD166.toInt()
        }

        private var sensorManager: SensorManager? = null
        private var lastShakeMs = 0L
        private var dragging = false

        // ── Fondo de imagen ─────────────────────────────────
        // NO es estado del motor: no va bajo Prefs.engineLock. Se publica del
        // hilo de carga al de render con @Volatile.
        @Volatile private var bgBitmap: Bitmap? = null
        @Volatile private var bgUri: String? = null
        private var bgLoader: Thread? = null
        private var surfaceW = 0
        private var surfaceH = 0
        private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val bgMatrix = Matrix()

        // ── Ciclo de vida ───────────────────────────────────
        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
            Prefs.get(this@ChemWallpaperService)
                .registerOnSharedPreferenceChangeListener(this)
            applyPrefs()
        }

        private fun applyPrefs() {
            val p = Prefs.get(this@ChemWallpaperService)
            bondStyle = p.getString(Prefs.KEY_STYLE, Prefs.STYLE_CIRCLES) ==
                    Prefs.STYLE_BONDS
            synchronized(Prefs.engineLock) {
                NativeEngine.setDragAlwaysReacts(
                    p.getBoolean(Prefs.KEY_DRAG_REACTS, true)
                )
            }
            syncBackground(p.getString(Prefs.KEY_BG_IMAGE, null))
        }

        /**
         * Arranca (o descarta) la carga del fondo. Se llama desde el hilo
         * principal; la decodificación va en su propio hilo porque una foto de
         * la galería tarda decenas de ms.
         */
        private fun syncBackground(uri: String?) {
            if (uri == null) {
                bgUri = null
                bgBitmap = null   // sin recycle(): el hilo de render puede estarlo pintando
                return
            }
            // onCreate() llama a applyPrefs() antes de conocer la surface;
            // se reintenta en onSurfaceChanged(), que vuelve a llamarlo.
            if (surfaceW <= 0 || surfaceH <= 0) return
            if (uri == bgUri && (bgBitmap != null || bgLoader?.isAlive == true)) return

            bgUri = uri
            bgBitmap = null
            val w = surfaceW; val h = surfaceH
            bgLoader = Thread({
                // Cualquier excepción NO capturada aquí mataría el proceso
                // entero (hilo propio → uncaught handler), no solo el fondo.
                try {
                    val bmp = decodeBackground(Uri.parse(uri), w, h)
                    // Si el usuario cambió de imagen mientras decodificábamos,
                    // este resultado ya no vale.
                    if (bmp != null && bgUri == uri) bgBitmap = bmp
                } catch (_: Throwable) { /* nos quedamos con el color sólido */ }
            }, "ChemBgLoad").also { it.start() }
        }

        /** Decodifica reducida al tamaño de pantalla y ya rotada según EXIF. */
        private fun decodeBackground(uri: Uri, w: Int, h: Int): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri).use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else {
                // Sub-muestreo conservador: nunca por debajo de la pantalla.
                // Se mide contra max(w,h) en ambos ejes para que valga igual
                // en vertical y en horizontal (no recargamos al rotar).
                val target = max(w, h)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= target &&
                       bounds.outHeight / (sample * 2) >= target) sample *= 2
                // Tope de memoria: una foto de 12 MP en una pantalla 1080p da
                // sample=1 con la regla de arriba (~24 MB en 565, el doble si
                // hay que rotarla por EXIF, y puede haber dos engines vivos:
                // preview del sistema + fondo real).
                val budget = 4L * w * h
                while ((bounds.outWidth / sample).toLong() *
                       (bounds.outHeight / sample) > budget) sample *= 2
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565  // sin alfa: la mitad de RAM
                }
                val bmp = contentResolver.openInputStream(uri).use {
                    BitmapFactory.decodeStream(it, null, opts)
                }
                if (bmp == null) null else rotateByExif(uri, bmp)
            }
        } catch (_: Throwable) {
            // Throwable, no Exception: decodeStream lanza OutOfMemoryError, que
            // es un Error. Permiso revocado, foto borrada, formato ilegible,
            // OOM... → nos quedamos con el color sólido.
            null
        }

        /** BitmapFactory ignora el EXIF: sin esto las fotos verticales salen tumbadas. */
        private fun rotateByExif(uri: Uri, bmp: Bitmap): Bitmap {
            val degrees = try {
                contentResolver.openInputStream(uri).use { stream ->
                    when (ExifInterface(stream!!).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                    )) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                }
            } catch (_: Exception) { 0f }
            if (degrees == 0f) return bmp
            // Se hornea aquí una sola vez: así el bucle de render solo hace
            // el center-crop, sin casos especiales de ejes intercambiados.
            val m = Matrix().apply { postRotate(degrees) }
            return try {
                Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            } catch (_: OutOfMemoryError) { bmp }
        }

        override fun onSharedPreferenceChanged(
            prefs: SharedPreferences?, key: String?
        ) = applyPrefs()  // la preview del selector refleja cambios al instante

        override fun onSurfaceChanged(
            holder: SurfaceHolder, format: Int, width: Int, height: Int
        ) {
            super.onSurfaceChanged(holder, format, width, height)
            surfaceW = width; surfaceH = height
            synchronized(Prefs.engineLock) {
                NativeEngine.init(
                    width.toFloat(), height.toFloat(),
                    resources.displayMetrics.density
                )
            }
            applyPrefs() // init puede haber creado el motor: reinyectar config
            surfaceReady = true
            if (isVisible) startRendering()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            surfaceReady = false
            stopRendering()
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            if (visible && surfaceReady) startRendering() else stopRendering()
        }

        override fun onDestroy() {
            Prefs.get(this@ChemWallpaperService)
                .unregisterOnSharedPreferenceChangeListener(this)
            stopRendering()
            // Nunca recycle(): stopRendering() usa join con timeout, así que no
            // podemos demostrar que el hilo de render ya no toca el bitmap.
            bgBitmap = null
            bgUri = null
            synchronized(Prefs.engineLock) { NativeEngine.destroy() }
            super.onDestroy()
        }

        // ── Entrada táctil ──────────────────────────────────
        override fun onTouchEvent(event: MotionEvent) {
            synchronized(Prefs.engineLock) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragging = NativeEngine.dragStart(event.x, event.y)
                        if (!dragging) NativeEngine.tap(event.x, event.y)
                    }
                    MotionEvent.ACTION_MOVE ->
                        if (dragging) NativeEngine.dragMove(event.x, event.y)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) NativeEngine.dragEnd()
                        dragging = false
                    }
                }
            }
            super.onTouchEvent(event)
        }

        // ── Acelerómetro (shake) ────────────────────────────
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
            val m = sqrt(
                event.values[0] * event.values[0] +
                event.values[1] * event.values[1] +
                event.values[2] * event.values[2]
            )
            val now = System.currentTimeMillis()
            if (m > SHAKE_THRESHOLD && now - lastShakeMs > SHAKE_COOLDOWN_MS) {
                lastShakeMs = now
                synchronized(Prefs.engineLock) { NativeEngine.shake() }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        // ── Bucle de render ─────────────────────────────────
        private fun startRendering() {
            if (running) return
            running = true
            sensorManager?.registerListener(
                this,
                sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER),
                SensorManager.SENSOR_DELAY_GAME
            )
            renderThread = Thread(::renderLoop, "ChemRender").also { it.start() }
        }

        private fun stopRendering() {
            running = false
            sensorManager?.unregisterListener(this)
            renderThread?.join(500)
            renderThread = null
        }

        private fun renderLoop() {
            var last = System.nanoTime()
            while (running) {
                val now = System.nanoTime()
                val dt = ((now - last) / 1e9f).coerceAtMost(1 / 20f)
                last = now

                val pCount: Int
                val fxCount: Int
                synchronized(Prefs.engineLock) {
                    NativeEngine.step(dt)
                    pCount = NativeEngine.getParticles(particleBuf)
                    fxCount = NativeEngine.getEffects(effectBuf)
                    cineKind = NativeEngine.getCine(cineBuf)
                }

                val holder = surfaceHolder
                var canvas: Canvas? = null
                try {
                    canvas = holder.lockHardwareCanvas() ?: holder.lockCanvas()
                    if (canvas != null) drawFrame(canvas, pCount, fxCount)
                } finally {
                    if (canvas != null) {
                        try { holder.unlockCanvasAndPost(canvas) }
                        catch (_: IllegalArgumentException) { /* surface muerta */ }
                    }
                }

                val targetFps = if (pCount == 0 && fxCount == 0) IDLE_FPS else ACTIVE_FPS
                val frameNs = 1_000_000_000L / targetFps
                val sleepNs = frameNs - (System.nanoTime() - now)
                if (sleepNs > 0) try {
                    Thread.sleep(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt())
                } catch (_: InterruptedException) { return }
            }
        }

        // ── Dibujo ──────────────────────────────────────────
        private fun drawFrame(c: Canvas, pCount: Int, fxCount: Int) {
            drawBackground(c)
            val density = resources.displayMetrics.density

            drawEffects(c, fxCount, density)

            for (i in 0 until pCount) {
                val o = i * P_STRIDE
                val x = particleBuf[o]; val y = particleBuf[o + 1]
                val r = particleBuf[o + 2]
                val species = particleBuf[o + 3].toInt()
                val born = particleBuf[o + 4]
                val fade = particleBuf[o + 5]
                val dragged = particleBuf[o + 6] > .5f
                val age = particleBuf[o + 7]
                if (species !in Chem.COLORS.indices) continue

                val scale = (1 + born * 1.5f) * fade
                val alpha = (fade * 255).toInt().coerceIn(0, 255)
                val structure =
                    if (bondStyle) Chem.STRUCTURES.getOrNull(species) else null

                if (structure != null) {
                    drawMolecule(c, structure, species, x, y, r, scale, alpha, age, density)
                } else {
                    drawCircleParticle(c, species, x, y, r, scale, alpha, density)
                }

                if (dragged) {
                    dragPaint.strokeWidth = 2 * density
                    c.drawCircle(x, y, r + 7 * density, dragPaint)
                }
            }

            // La viñeta va la última: oscurece TODO lo que no es la reacción.
            if (cineKind != 0) drawVignette(c)
        }

        /** Foco de la cinemática: claro sobre la reacción, oscuro alrededor. */
        private fun drawVignette(c: Canvas) {
            val focus = cineBuf[3]
            if (focus <= 0.01f) return
            val x = cineBuf[1]; val y = cineBuf[2]
            val w = c.width.toFloat(); val h = c.height.toFloat()
            // Radio hasta la esquina más lejana: así el degradado cubre la pantalla.
            val far = max(
                max(hypot(x, y), hypot(w - x, y)),
                max(hypot(x, h - y), hypot(w - x, h - y))
            )
            if (far <= 1f) return
            val hole = (cineBuf[4] / far).coerceIn(0.02f, 0.95f)
            val dark = Color.argb((focus * 205).toInt().coerceIn(0, 255), 3, 5, 12)

            vignettePaint.shader = RadialGradient(
                x, y, far,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, dark),
                floatArrayOf(0f, hole, 1f), Shader.TileMode.CLAMP
            )
            c.drawRect(0f, 0f, w, h, vignettePaint)
            vignettePaint.shader = null
        }

        /** Imagen del usuario en center-crop + velo; si no hay, color sólido. */
        private fun drawBackground(c: Canvas) {
            val bmp = bgBitmap ?: run { c.drawColor(Chem.BG_COLOR); return }
            val sw = bmp.width.toFloat(); val sh = bmp.height.toFloat()
            if (sw <= 0 || sh <= 0) { c.drawColor(Chem.BG_COLOR); return }

            val scale = max(c.width / sw, c.height / sh)   // cubrir sin deformar
            bgMatrix.setScale(scale, scale)
            bgMatrix.postTranslate(
                (c.width - sw * scale) / 2f, (c.height - sh * scale) / 2f
            )
            c.drawBitmap(bmp, bgMatrix, bgPaint)
            c.drawColor(Chem.BG_SCRIM)
        }

        private fun drawCircleParticle(
            c: Canvas, species: Int, x: Float, y: Float,
            r: Float, scale: Float, alpha: Int, density: Float
        ) {
            val color = Chem.COLORS[species]

            haloPaint.shader = RadialGradient(
                x, y, r * 2.2f * scale,
                intArrayOf((color and 0x00FFFFFF) or 0x55000000,
                           color and 0x00FFFFFF),
                null, Shader.TileMode.CLAMP
            )
            haloPaint.alpha = alpha
            c.drawCircle(x, y, r * 2.2f * scale, haloPaint)
            haloPaint.shader = null

            bodyPaint.color = color
            bodyPaint.alpha = alpha
            c.drawCircle(x, y, r * scale, bodyPaint)
            glintPaint.alpha = (alpha * .35f).toInt()
            c.drawCircle(x - r * .3f, y - r * .35f, r * .3f * scale, glintPaint)

            labelPaint.color = Chem.BG_COLOR
            labelPaint.alpha = alpha
            labelPaint.textSize = max(9f * density, r * .75f)
            c.drawText(
                Chem.LABELS[species], x,
                y - (labelPaint.ascent() + labelPaint.descent()) / 2, labelPaint
            )
        }

        private fun drawMolecule(
            c: Canvas, s: Chem.Structure, species: Int, x: Float, y: Float,
            r: Float, scale: Float, alpha: Int, age: Float, density: Float
        ) {
            // Rotación lenta y continua; fase distinta por especie para
            // que no giren todas sincronizadas.
            val angle = age * .5f + species * 1.3f
            val ca = cos(angle); val sa = sin(angle)
            val rr = r * scale

            fun ax(a: Chem.Atom) = x + (a.dx * ca - a.dy * sa) * rr
            fun ay(a: Chem.Atom) = y + (a.dx * sa + a.dy * ca) * rr

            // halo suave de la molécula completa
            val color = Chem.COLORS[species]
            haloPaint.shader = RadialGradient(
                x, y, rr * 2f,
                intArrayOf((color and 0x00FFFFFF) or 0x33000000,
                           color and 0x00FFFFFF),
                null, Shader.TileMode.CLAMP
            )
            haloPaint.alpha = alpha
            c.drawCircle(x, y, rr * 2f, haloPaint)
            haloPaint.shader = null

            // enlaces (líneas paralelas según orden: simple/doble/triple)
            bondPaint.alpha = (alpha * .85f).toInt()
            for (b in s.bonds) {
                val a1 = s.atoms[b.a]; val a2 = s.atoms[b.b]
                val x1 = ax(a1); val y1 = ay(a1)
                val x2 = ax(a2); val y2 = ay(a2)
                val nx = -(y2 - y1); val ny = x2 - x1
                val len = max(1f, sqrt(nx * nx + ny * ny))
                val sep = 2.4f * density
                bondPaint.strokeWidth = 2.2f * density
                for (k in 0 until b.order) {
                    val off = (k - (b.order - 1) / 2f) * sep
                    val ox = nx / len * off; val oy = ny / len * off
                    c.drawLine(x1 + ox, y1 + oy, x2 + ox, y2 + oy, bondPaint)
                }
            }

            // átomos encima de los enlaces
            for (a in s.atoms) {
                val axv = ax(a); val ayv = ay(a)
                val ar = a.rScale * rr
                bodyPaint.color = Chem.COLORS[a.species]
                bodyPaint.alpha = alpha
                c.drawCircle(axv, ayv, ar, bodyPaint)
                glintPaint.alpha = (alpha * .35f).toInt()
                c.drawCircle(axv - ar * .3f, ayv - ar * .35f, ar * .3f, glintPaint)
            }

            // fórmula pequeña bajo la molécula (clara, no invertida)
            labelPaint.color = 0xFFCDD8F2.toInt()
            labelPaint.alpha = (alpha * .8f).toInt()
            labelPaint.textSize = max(8f * density, r * .45f)
            c.drawText(Chem.LABELS[species], x, y + rr * 1.55f, labelPaint)
        }

        private fun drawEffects(c: Canvas, fxCount: Int, density: Float) {
            for (i in 0 until fxCount) {
                val o = i * FX_STRIDE
                val type = effectBuf[o].toInt()
                val x = effectBuf[o + 1]; val y = effectBuf[o + 2]
                val k = effectBuf[o + 3]
                val species = effectBuf[o + 4].toInt()
                val color = if (species in Chem.COLORS.indices) Chem.COLORS[species]
                            else 0xFFFFD166.toInt()
                val alpha = ((1 - k) * 255).toInt().coerceIn(0, 255)

                when (type) {
                    0, 1 -> { // ring / flash
                        fxPaint.color = color
                        fxPaint.alpha = alpha
                        fxPaint.strokeWidth = 2 * density
                        c.drawCircle(x, y, (10 + k * 50) * density, fxPaint)
                    }
                    2 -> { // pop: rayos
                        fxPaint.color = color
                        fxPaint.alpha = alpha
                        fxPaint.strokeWidth = 1.5f * density
                        val r1 = (8 + k * 30) * density
                        val r2 = r1 + 10 * density
                        for (sIdx in 0 until 6) {
                            val a = sIdx / 6f * (2 * Math.PI).toFloat()
                            c.drawLine(
                                x + cos(a) * r1, y + sin(a) * r1,
                                x + cos(a) * r2, y + sin(a) * r2, fxPaint
                            )
                        }
                    }
                    3 -> { // boom: gradiente radial
                        val r = (30 + k * 160) * density
                        boomPaint.shader = RadialGradient(
                            x, y, r,
                            intArrayOf(
                                Color.argb(((1 - k) * 230).toInt(), 255, 209, 102),
                                Color.argb(((1 - k) * 128).toInt(), 255, 80, 40),
                                Color.TRANSPARENT
                            ),
                            floatArrayOf(0f, .5f, 1f), Shader.TileMode.CLAMP
                        )
                        c.drawCircle(x, y, r, boomPaint)
                        boomPaint.shader = null
                    }
                    4 -> { // onda expansiva: anillo que cruza toda la pantalla
                        val maxR = hypot(c.width.toFloat(), c.height.toFloat())
                        fxPaint.color = 0xFFFFE0A0.toInt()
                        fxPaint.alpha = ((1 - k) * 220).toInt().coerceIn(0, 255)
                        fxPaint.strokeWidth = (1.5f + 10f * (1 - k)) * density
                        c.drawCircle(x, y, k * maxR, fxPaint)
                    }
                }
            }
        }
    }
}
