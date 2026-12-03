package com.proxyandroid.panel

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicLong

// Contador de FPS no canto inferior esquerdo, atualizando a cada 1 segundo.
// Mesmo método do ScreenLite: espelha a tela (MediaProjection + VirtualDisplay) e conta
// quantos quadros reais a tela entregou no último segundo.
class FpsService : Service() {

    companion object {
        @Volatile var rodando = false
        @Volatile var camada: String? = null
        @Volatile var debug: String = ""

        private const val CANAL = "fps"
        private const val ID_NOTIF = 4201

        fun iniciar(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, FpsService::class.java)
                .putExtra("resultCode", resultCode)
                .putExtra("data", data)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun parar(ctx: Context) {
            ctx.stopService(Intent(ctx, FpsService::class.java))
        }
    }

    private val ui = Handler(Looper.getMainLooper())
    private var janela: WindowManager? = null
    private var texto: TextView? = null
    @Volatile private var ativo = false
    private var fio: Thread? = null

    private var projecao: MediaProjection? = null
    private var tela: VirtualDisplay? = null
    private var leitor: ImageReader? = null
    private var fioImagens: HandlerThread? = null
    private val quadros = AtomicLong(0)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getBooleanExtra("parar", false) == true) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (ativo) return START_NOT_STICKY

        // O Android 14+ exige o serviço em primeiro plano ANTES de usar a captura de tela
        iniciarForeground()

        val codigo = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val dados = dadosCaptura(intent)
        if (dados == null) {
            debug = "Sem autorização de captura de tela"
            stopSelf()
            return START_NOT_STICKY
        }
        if (!criarOverlay() || !iniciarCaptura(codigo, dados)) {
            stopSelf()
            return START_NOT_STICKY
        }

        ativo = true
        rodando = true
        camada = "captura de tela"
        fio = Thread { laco() }.also {
            it.isDaemon = true
            it.start()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ativo = false
        rodando = false
        camada = null
        fio?.interrupt()
        try { tela?.release() } catch (e: Exception) { }
        try { leitor?.close() } catch (e: Exception) { }
        try { projecao?.stop() } catch (e: Exception) { }
        fioImagens?.quitSafely()
        try {
            texto?.let { janela?.removeView(it) }
        } catch (e: Exception) { }
        texto = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun dadosCaptura(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
        else intent.getParcelableExtra("data")
    }

    // ---------- Notificação (obrigatória para manter o serviço vivo) ----------
    private fun iniciarForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CANAL, "FPS na tela", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val parar = PendingIntent.getService(
            this, 1, Intent(this, FpsService::class.java).putExtra("parar", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_turbo_fg)
            .setContentTitle("Mostrando FPS")
            .setContentText("Toque em Parar para esconder o contador")
            .setContentIntent(abrir)
            .addAction(0, "Parar", parar)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, ID_NOTIF, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    // ---------- Texto na tela ----------
    private fun criarOverlay(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            debug = "Falta a permissão Exibir sobre outros apps"
            return false
        }
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d + 0.5f).toInt()

        val tv = TextView(this).apply {
            text = "FPS --"
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(12), dp(3))
            // barrinha preta atrás do número, colada no canto inferior esquerdo
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9000000"))
                val r = dp(8).toFloat()
                cornerRadii = floatArrayOf(0f, 0f, r, r, 0f, 0f, 0f, 0f)
            }
        }

        @Suppress("DEPRECATION")
        val tipo = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            tipo,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = dp(22) // afastado da borda curva da tela
            y = 0
        }

        return try {
            janela = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            janela?.addView(tv, lp)
            texto = tv
            true
        } catch (e: Exception) {
            debug = "Falha ao mostrar o contador: ${e.message}"
            false
        }
    }

    // ---------- Contagem de quadros (captura de tela) ----------
    private fun iniciarCaptura(codigo: Int, dados: Intent): Boolean {
        return try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mgr.getMediaProjection(codigo, dados)
            // Android 14+ exige um callback registrado antes de criar o VirtualDisplay
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    ui.post { stopSelf() }
                }
            }, ui)
            projecao = mp

            // Espelho minúsculo: só serve para contar quantos quadros a tela entrega
            val m = resources.displayMetrics
            val esc = 160f / maxOf(m.widthPixels, m.heightPixels).toFloat()
            val w = maxOf(2, (m.widthPixels * esc).toInt())
            val h = maxOf(2, (m.heightPixels * esc).toInt())

            val th = HandlerThread("fps-quadros").also { it.start() }
            fioImagens = th
            val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            r.setOnImageAvailableListener({ leitorAtual ->
                try {
                    leitorAtual.acquireLatestImage()?.close()
                } catch (e: Exception) { }
                quadros.incrementAndGet()
            }, Handler(th.looper))
            leitor = r

            tela = mp.createVirtualDisplay(
                "OtimizadorFps", w, h, m.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
            )
            true
        } catch (e: Exception) {
            debug = "Falha ao iniciar a captura: ${e.message}"
            false
        }
    }

    private fun laco() {
        var ultimo = quadros.get()
        var t0 = SystemClock.elapsedRealtime()
        while (ativo) {
            try {
                Thread.sleep(1000)
            } catch (e: InterruptedException) {
                break
            }
            val agora = quadros.get()
            val t = SystemClock.elapsedRealtime()
            val dt = (t - t0).coerceAtLeast(1)
            val fps = ((agora - ultimo) * 1000 / dt).toInt().coerceAtLeast(0)
            ultimo = agora
            t0 = t
            debug = "Método: captura de tela (igual ao ScreenLite). Quadros no último segundo: $fps"
            ui.post { texto?.text = "FPS $fps" }
        }
    }
}
