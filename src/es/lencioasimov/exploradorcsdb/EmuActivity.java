// Pantalla del emulador nativo (0.37) — LencioAsimov, con Muse.
//
// Sustituye a EmulatorJS/WASM: el núcleo vice_x64 de libretro corre
// nativo arm64 (ver nativo/frontend.c) porque con 1541 real el WASM
// saturaba la CPU del móvil de pruebas (carga multidisco ~2,5 min, caídas a
// ~42 fps, petardeo; medido 2026-12-31). Esta actividad pinta el
// frame en una SurfaceView, reproduce el audio con AudioTrack (su
// escritura bloqueante marca el ritmo), ofrece teclado C64 y mando
// ocultos por defecto, botones de disco para multidisco y pantalla
// completa apaisada inmersiva. Durante la carga en disco completo
// corre en warp (sin freno ni audio) hasta que la demo suena.
package es.lencioasimov.exploradorcsdb;

import android.app.Activity;
import android.app.UiModeManager;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public class EmuActivity extends Activity {
    private static final String TAG = "ExploradorNativo";
    static { System.loadLibrary("frontend"); }

    // Puente JNI con nativo/frontend.c.
    private native boolean nativoIniciar(String rutaNucleo, String rutaDemo,
            String dirSistema, String dirGuardado, String opciones,
            ByteBuffer bufferVideo, int anchoBuf, int altoBuf,
            ByteBuffer bufferAudio);
    private native void nativoFrame();
    private native void nativoWarp(boolean activo);
    private native long nativoFrames();
    private native double nativoRms();
    private native long nativoAudioFrames();
    private native double nativoBrillo();
    private native long nativoHashFrame();
    private native long nativoTamanoFrame();
    private native void nativoTecla(int codigoRetro, boolean pulsada);
    private native void nativoMando(int mascara);
    private native int nativoNumDiscos();
    private native int nativoDiscoActual();
    private native boolean nativoCambiarDisco(int indice);
    private native byte[] nativoGuardarEstado();
    private native boolean nativoCargarEstado(byte[] estado);
    private native void nativoCerrar();
    private native long nativoLed();

    private static final int ANCHO_BUF = 384, ALTO_BUF = 272;
    private ByteBuffer bufferVideo;
    private ByteBuffer bufferAudio;
    private java.nio.ShortBuffer vistaAudio;
    private Bitmap bitmap;
    private Bitmap bitmapPintar;
    private final Object cerrojoNucleo = new Object();
    private final Object cerrojoVideo = new Object();
    private boolean framePendiente = false;
    private Thread hiloPintor;
    private SurfaceView superficie;
    private AudioTrack audio;
    private volatile boolean corriendo = false;
    private volatile boolean enWarp = false;
    private Thread hiloEmu;
    private TextView diag;
    private LinearLayout filaDiscos;
    private FrameLayout raizVista;
    private LinearLayout barraControles;
    private LinearLayout inferiorVista;
    private final List<Button> botonesControl = new ArrayList<>();
    private android.widget.TextView ledDisco;
    private volatile boolean ledEncendido = false;
    private LinearLayout teclado;
    private Button botonTeclado;
    private Button botonMando;
    private LinearLayout mandoVista;
    private boolean completa = false;
    // Android TV (0.46): apaisado completo natural y mando.
    private boolean esTv;
    private int mascaraMandoRemoto = 0;
    private final List<Button> botonesDisco = new ArrayList<>();
    private String[] nombresDiscos = new String[0];
    private boolean discoCompleto = false;
    private long inicioMs = 0, warpFinMs = 0, framesWarpFin = 0;

    // Estadísticas de pacing/audio para diagnóstico (solo log):
    // el usuario ve un stutter cada ~5 s y el sonido «regular» pese a
    // 0 underruns; hace falta medir intervalos reales, no medias.
    private volatile long estN = 0, estSumaUs = 0, estMaxUs = 0;
    private volatile long estMas24 = 0, estMas30 = 0, estMas40 = 0;
    private volatile long estPintarMaxUs = 0, estFrameMaxUs = 0;
    private volatile long estFrameSumaUs = 0, estPintarSumaUs = 0;
    private volatile long estAudioMaxUs = 0, estAudioN = 0;
    private volatile long estAudioMuestras = 0, estPico = 0;
    private volatile long estClip = 0, estEscritos = 0;
    private volatile long estVsyncN = 0, estVsyncMaxUs = 0;
    private volatile long estVsyncMas20 = 0;
    private final StringBuilder estTirones = new StringBuilder();

    // Llamado desde C (hilo del emulador) con el buffer directo ya
    // relleno: sin asignar un short[] por frame (GC periódico).
    // El ritmo NO lo marca esta escritura: lo marca el reloj del
    // bucle (ver arrancarEmulador); aquí solo se entrega el audio.
    public void escribirAudio(int framesAudio) {
        long t0 = System.nanoTime();
        // Pico y recorte: calidad de audio medida, no solo huecos.
        vistaAudio.position(0);
        vistaAudio.limit(framesAudio * 2);
        while (vistaAudio.hasRemaining()) {
            int m = vistaAudio.get();
            int a = m < 0 ? -m : m;
            if (a > estPico) estPico = a;
            if (a >= 32767) estClip++;
        }
        estAudioMuestras += framesAudio;
        estAudioN++;
        if (audio != null) {
            bufferAudio.position(0);
            bufferAudio.limit(framesAudio * 4);
            int escritos = audio.write(bufferAudio, framesAudio * 4,
                    AudioTrack.WRITE_BLOCKING);
            if (escritos > 0) estEscritos += escritos / 4;
        }
        long us = (System.nanoTime() - t0) / 1000;
        if (us > estAudioMaxUs) estAudioMaxUs = us;
    }

    // Objetivo de nivel de audio: ~186 ms. Con ~100 ms, al entrar
    // en pantalla completa el nivel cayó a ~400 frames y hubo 111
    // underruns en 20 s (medido en el móvil de pruebas, 0.39); con más colchón
    // la transición no vacía el buffer.
    private static final int NIVEL_AUDIO = 8192;

    // Ceba el buffer de audio con silencio hasta el objetivo:
    // sin ceba, el primer tirón de CPU dejaría el buffer a cero.
    // Solo rellena lo que falta (en cambios de disco ya hay nivel).
    private void cebarAudio() {
        if (audio == null) return;
        long cabeza = audio.getPlaybackHeadPosition() & 0xffffffffL;
        long nivel = estEscritos - cabeza;
        int framesSilencio = (int) Math.max(0,
                Math.min(NIVEL_AUDIO, NIVEL_AUDIO - nivel));
        if (framesSilencio == 0) return;
        bufferAudio.position(0);
        bufferAudio.limit(framesSilencio * 4);
        for (int i = 0; i < framesSilencio * 4; i++)
            bufferAudio.put(i, (byte) 0);
        int escritos = audio.write(bufferAudio, framesSilencio * 4,
                AudioTrack.WRITE_BLOCKING);
        if (escritos > 0) estEscritos += escritos / 4;
    }

    @Override
    protected void onCreate(Bundle estado) {
        super.onCreate(estado);
        // Prueba automatizada por ADB (0.39): ver MainActivity.
        if (getIntent().getBooleanExtra("pruebaSobreBloqueo", false)
                && Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiModeManager ui = (UiModeManager) getSystemService(
                Context.UI_MODE_SERVICE);
        esTv = ui != null && ui.getCurrentModeType()
                == Configuration.UI_MODE_TYPE_TELEVISION;
        setRequestedOrientation(esTv
                ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        discoCompleto = getIntent().getBooleanExtra("discoCompleto", false);
        nombresDiscos = getIntent().getStringArrayExtra("discos");
        if (nombresDiscos == null) nombresDiscos = new String[0];
        String titulo = getIntent().getStringExtra("titulo");

        FrameLayout raiz = new FrameLayout(this);
        raizVista = raiz;
        raiz.setBackgroundColor(Color.BLACK);
        // Insets del sistema (0.63): con targetSdk 35, Android 15+
        // dibuja la app de borde a borde aunque no estemos en
        // pantalla completa, y la barra de controles quedaba bajo
        // la barra de estado (solo asomaba el joystick) y los
        // discos bajo la de navegación en algunos teléfonos
        // (captura de el usuario, 2027-01-02). La raíz se rellena con
        // los insets de barras y recorte de cámara: todo el
        // contenido (controles, demo y discos) queda en la zona
        // segura. En pantalla completa las barras se ocultan y
        // sus insets pasan a cero solos; el recorte se sigue
        // respetando. En TV no se toca nada.
        if (!esTv) {
            raiz.setOnApplyWindowInsetsListener((v, insets) -> {
                int izq, arr, der, aba;
                if (Build.VERSION.SDK_INT >= 30) {
                    android.graphics.Insets barras = insets.getInsets(
                            WindowInsets.Type.systemBars());
                    android.graphics.Insets recorte = insets.getInsets(
                            WindowInsets.Type.displayCutout());
                    izq = Math.max(barras.left, recorte.left);
                    arr = Math.max(barras.top, recorte.top);
                    der = Math.max(barras.right, recorte.right);
                    aba = Math.max(barras.bottom, recorte.bottom);
                } else {
                    izq = insets.getSystemWindowInsetLeft();
                    arr = insets.getSystemWindowInsetTop();
                    der = insets.getSystemWindowInsetRight();
                    aba = insets.getSystemWindowInsetBottom();
                }
                v.setPadding(izq, arr, der, aba);
                // Recolocar con el tamaño útil ya sin barras.
                v.post(() -> colocarControlesMovil(
                        v.getWidth() - v.getPaddingLeft()
                                - v.getPaddingRight(),
                        v.getHeight() - v.getPaddingTop()
                                - v.getPaddingBottom()));
                return insets;
            });
        }
        superficie = new SurfaceView(this);
        superficie.getHolder().setFixedSize(384, 272);
        // RGB565 de punta a punta: es el formato que entrega el
        // núcleo, así no hay conversión por frame robando CPU al
        // ReSID (medido: parte pesada a ~48 fps con conversión).
        superficie.getHolder().setFormat(
                android.graphics.PixelFormat.RGB_565);
        // Caja 4:3 centrada: la superficie 384x272 se escala a
        // esta caja por SurfaceFlinger sin deformar.
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int anchoCaja = Math.min(dm.widthPixels, dm.heightPixels * 4 / 3);
        FrameLayout.LayoutParams lpSup = new FrameLayout.LayoutParams(
                anchoCaja, anchoCaja * 3 / 4);
        lpSup.gravity = Gravity.CENTER;
        raiz.addView(superficie, lpSup);

        // Controles: en TV van en vertical en la franja negra
        // izquierda (el usuario, 2027-01-01), sin tapar la demo; en
        // el móvil en vertical van arriba, en la franja negra
        // superior, y en apaisado en la izquierda como en TV
        // (0.62, ver colocarControlesMovil).
        LinearLayout barra = new LinearLayout(this);
        barraControles = barra;
        barra.setOrientation(esTv ? LinearLayout.VERTICAL
                : LinearLayout.HORIZONTAL);
        barra.setGravity(esTv ? Gravity.CENTER : Gravity.END);
        botonTeclado = botonBarra("⌨", v -> alternar(teclado));
        botonTeclado.setId(View.generateViewId());
        barra.addView(botonTeclado);
        botonesControl.add(botonTeclado);
        botonMando = botonBarra("🕹", v -> alternar(mandoVista));
        botonMando.setId(View.generateViewId());
        barra.addView(botonMando);
        botonesControl.add(botonMando);
        // En TV la demo ya nace a pantalla completa y este botón
        // no hace nada (el usuario, 2027-01-01): fuera de la franja.
        // En el móvil se queda, ahí sí alterna la vista.
        if (!esTv) {
            Button botonCompleta = botonBarra("⛶",
                    v -> alternarCompleta());
            botonCompleta.setId(View.generateViewId());
            barra.addView(botonCompleta);
            botonesControl.add(botonCompleta);
        }
        Button botonCerrar = botonBarra("✕", v -> finish());
        botonCerrar.setId(View.generateViewId());
        barra.addView(botonCerrar);
        botonesControl.add(botonCerrar);
        if (esTv) {
            // Cruceta vertical entre controles; a la derecha se
            // salta a los discos (en pintarBotonesDisco).
            for (int i = 0; i < botonesControl.size(); i++) {
                Button b = botonesControl.get(i);
                b.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                if (i > 0) b.setNextFocusUpId(
                        botonesControl.get(i - 1).getId());
                if (i + 1 < botonesControl.size()) b.setNextFocusDownId(
                        botonesControl.get(i + 1).getId());
            }
        }
        FrameLayout.LayoutParams lpBarra = new FrameLayout.LayoutParams(
                esTv ? franjaTv(dm.widthPixels, dm.heightPixels)
                        : FrameLayout.LayoutParams.MATCH_PARENT,
                esTv ? FrameLayout.LayoutParams.MATCH_PARENT
                        : FrameLayout.LayoutParams.WRAP_CONTENT);
        // Ojo (0.62): CENTER_VERTICAL es solo para la franja TV;
        // en el móvil dejaba la barra semitransparente en medio
        // de la demo en vertical (el usuario: «sale en medio de la
        // demo»). En móvil nace arriba y al girar se recoloca.
        lpBarra.gravity = esTv
                ? Gravity.LEFT | Gravity.CENTER_VERTICAL
                : Gravity.TOP;
        raiz.addView(barra, lpBarra);

        // Diagnóstico temporal (fps/huecos) hasta verificar todo.
        diag = new TextView(this);
        diag.setTextColor(Color.YELLOW);
        diag.setTextSize(11);
        diag.setVisibility(View.GONE);
        diag.setText("Cargando " + (titulo == null ? "" : titulo) + "…");
        FrameLayout.LayoutParams lpDiag = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lpDiag.topMargin = 90;
        raiz.addView(diag, lpDiag);

        // Zona inferior apilada (0.42): botones de disco ENCIMA
        // del teclado/mando. Antes cada vista iba anclada abajo
        // por separado y el teclado tapaba el selector de discos
        // (el usuario, 2026-12-31: «no aparece el selector de discos»).
        LinearLayout inferior = new LinearLayout(this);
        inferiorVista = inferior;
        inferior.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams lpInf = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lpInf.gravity = Gravity.BOTTOM;
        if (esTv) {
            // Teclado/mando solo sobre el ancho de la demo, entre
            // franjas; la demo se encoge al abrirlos (ajustarDemo).
            int franja = franjaTv(dm.widthPixels, dm.heightPixels);
            lpInf.leftMargin = franja;
            lpInf.rightMargin = franja;
        }
        raiz.addView(inferior, lpInf);

        // Botones de disco: en TV en vertical en la franja negra
        // derecha con el LED (el usuario, 2027-01-01); en el móvil en
        // fila encima del teclado, como hasta ahora.
        filaDiscos = new LinearLayout(this);
        filaDiscos.setOrientation(esTv ? LinearLayout.VERTICAL
                : LinearLayout.HORIZONTAL);
        filaDiscos.setGravity(Gravity.CENTER);
        if (esTv) {
            FrameLayout.LayoutParams lpDiscos =
                    new FrameLayout.LayoutParams(
                            franjaTv(dm.widthPixels, dm.heightPixels),
                            FrameLayout.LayoutParams.WRAP_CONTENT);
            lpDiscos.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            raiz.addView(filaDiscos, lpDiscos);
        } else {
            inferior.addView(filaDiscos);
        }
        pintarBotonesDisco();

        teclado = crearTeclado();
        teclado.setVisibility(View.GONE);
        inferior.addView(teclado);

        mandoVista = crearMando();
        mandoVista.setVisibility(View.GONE);
        inferior.addView(mandoVista);

        setContentView(raiz);
        if (esTv) {
            // En el salón la demo nace a pantalla completa apaisada;
            // barra, LED y discos quedan como overlay enfocable.
            completa = false;
            alternarCompleta();
            raiz.post(this::ajustarDemo);
            botonTeclado.post(() -> botonTeclado.requestFocus());
        }

        bufferVideo = ByteBuffer.allocateDirect(ANCHO_BUF * ALTO_BUF * 2);
        bufferVideo.order(ByteOrder.nativeOrder());
        bufferAudio = ByteBuffer.allocateDirect(65536);
        bufferAudio.order(ByteOrder.nativeOrder());
        vistaAudio = bufferAudio.asShortBuffer();
        bitmap = Bitmap.createBitmap(ANCHO_BUF, ALTO_BUF,
                Bitmap.Config.RGB_565);
        bitmapPintar = Bitmap.createBitmap(ANCHO_BUF, ALTO_BUF,
                Bitmap.Config.RGB_565);
        corriendo = true;
        arrancarPintor();

        crearAudio();
        arrancarLed();
        arrancarEmulador();
        // Vsyncs reales de pantalla (Choreographer en hilo UI).
        android.view.Choreographer.getInstance().postFrameCallback(
                new android.view.Choreographer.FrameCallback() {
                    private long previo = 0;
                    @Override public void doFrame(long tNs) {
                        if (previo > 0 && !enWarp) {
                            long us = (tNs - previo) / 1000;
                            estVsyncN++;
                            if (us > estVsyncMaxUs) estVsyncMaxUs = us;
                            if (us > 20000) estVsyncMas20++;
                        }
                        previo = tNs;
                        if (corriendo)
                            android.view.Choreographer.getInstance()
                                    .postFrameCallback(this);
                    }
                });
        // Diagnóstico cada 5 s: fps, huecos y pacing real.
        new Thread(() -> {
            long f0 = 0, t0 = System.currentTimeMillis();
            while (corriendo) {
                try { Thread.sleep(5000); } catch (Exception e) { return; }
                long f = nativoFrames(), t = System.currentTimeMillis();
                double fps = (f - f0) * 1000.0 / Math.max(1, t - t0);
                f0 = f; t0 = t;
                int huecos = audio != null && Build.VERSION.SDK_INT >= 24
                        ? audio.getUnderrunCount() : -1;
                long cabeza = audio != null
                        ? audio.getPlaybackHeadPosition() & 0xffffffffL : 0;
                String texto = "Diagnóstico temporal: frames=" + f
                        + " fpsEmu=" + String.format("%.2f", fps)
                        + " huecosAudio=" + huecos
                        + " disco=" + (nativoDiscoActual() + 1) + "/"
                        + Math.max(1, nativoNumDiscos())
                        + (warpFinMs > 0 ? " cargaMs=" + (warpFinMs - inicioMs)
                                + " framesCarga=" + framesWarpFin : "");
                long led = nativoLed();
                Log.i(TAG, texto + " ledBits=" + (led & 0xFF)
                        + " ledTrans=" + ((led >> 8) & 0xFFFFFF)
                        + " ledFramesDesde=" + (led >> 32)
                        + " enWarp=" + enWarp);

                synchronized (estTirones) {
                    Log.i(TAG, "PACING n=" + estN
                            + " mediaMs=" + (estN > 0
                                    ? String.format("%.2f",
                                            estSumaUs / 1000.0 / estN) : "-")
                            + " maxMs=" + String.format("%.1f",
                                    estMaxUs / 1000.0)
                            + " mas24=" + estMas24 + " mas30=" + estMas30
                            + " mas40=" + estMas40
                            + " pintarMaxMs=" + String.format("%.1f",
                                    estPintarMaxUs / 1000.0)
                            + " frameMaxMs=" + String.format("%.1f",
                                    estFrameMaxUs / 1000.0)
                            + " frameMediaMs=" + (estN > 0
                                    ? String.format("%.1f",
                                            estFrameSumaUs / 1000.0 / estN)
                                    : "-")
                            + " pintarMediaMs=" + (estN > 0
                                    ? String.format("%.1f",
                                            estPintarSumaUs / 1000.0 / estN)
                                    : "-")
                            + " audioWriteMaxMs=" + String.format("%.1f",
                                    estAudioMaxUs / 1000.0)
                            + " vsyncN=" + estVsyncN
                            + " vsyncMaxMs=" + String.format("%.1f",
                                    estVsyncMaxUs / 1000.0)
                            + " vsyncMas20=" + estVsyncMas20
                            + " tirones=[" + estTirones + "]");
                    Log.i(TAG, "AUDIO lotes=" + estAudioN
                            + " muestrasPorLote=" + (estAudioN > 0
                                    ? estAudioMuestras / estAudioN : 0)
                            + " pico=" + estPico + " clip=" + estClip
                            + " escritos=" + estEscritos
                            + " cabeza=" + cabeza
                            + " enBuffer=" + (estEscritos - cabeza));
                    estN = 0; estSumaUs = 0; estMaxUs = 0;
                    estMas24 = 0; estMas30 = 0; estMas40 = 0;
                    estPintarMaxUs = 0; estFrameMaxUs = 0;
                    estFrameSumaUs = 0; estPintarSumaUs = 0;
                    estAudioMaxUs = 0; estAudioN = 0;
                    estAudioMuestras = 0; estPico = 0; estClip = 0;
                    estVsyncN = 0; estVsyncMaxUs = 0; estVsyncMas20 = 0;
                    estTirones.setLength(0);
                }
            }
        }).start();
    }

    // Sondeo rápido del LED de disco (cada 40 ms): sigue el LED
    // real de la unidad (led 1 del núcleo) con retención de
    // 6 frames para que el parpadeo se vea sin quedarse fijo
    // (el usuario: «parpadee según actividad, no siempre encendida»).
    private void arrancarLed() {
        new Thread(() -> {
            while (corriendo) {
                try { Thread.sleep(40); } catch (Exception e) { return; }
                long led = nativoLed();
                boolean enc = (led & 0x02) != 0
                        || ((led >> 32) >= 0 && (led >> 32) < 6);
                if (enc != ledEncendido) {
                    ledEncendido = enc;
                    runOnUiThread(() -> {
                        if (ledDisco != null) ledDisco.setTextColor(
                                ledEncendido ? 0xFF00E676 : 0xFF1B3A1B);
                    });
                }
            }
        }).start();
    }

    private Button botonBarra(String texto, View.OnClickListener accion) {
        Button b = new Button(this);
        b.setText(texto);
        b.setTextSize(esTv ? 20 : 16);
        b.setAlpha(0.9f);
        if (!esTv) {
            // Tamaño fijo en móvil (0.63): sin esto, el mínimo
            // por defecto del Button varía con el teléfono y la
            // escala de fuente, y la barra podía no caber entera
            // en la franja superior.
            float densidad = getResources().getDisplayMetrics().density;
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            b.setPadding(0, 0, 0, 0);
            b.setLayoutParams(new LinearLayout.LayoutParams(
                    (int) (56 * densidad), (int) (48 * densidad)));
        }
        focoVisible(b);
        b.setOnClickListener(accion);
        return b;
    }

    // Foco de mando visible (Android TV): fondo claro al enfocar,
    // para saber siempre dónde está la cruceta en el salón.
    private void focoVisible(Button b) {
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        StateListDrawable fondo = new StateListDrawable();
        fondo.addState(new int[]{android.R.attr.state_focused},
                new ColorDrawable(0xFF2E7D32));
        fondo.addState(new int[]{},
                new ColorDrawable(0xAA23235F));
        b.setBackground(fondo);
        b.setTextColor(Color.WHITE);
    }
    private void alternar(View v) {
        boolean abrir = v.getVisibility() != View.VISIBLE;
        v.setVisibility(abrir ? View.VISIBLE : View.GONE);
        if (esTv) v.post(this::ajustarDemo);
        if (esTv && abrir) v.post(() -> enfocarPrimero(v));
    }

    // Ancho de cada franja negra lateral en TV: lo que sobra a
    // los lados de la demo 4:3 a pantalla completa.
    private int franjaTv(int ancho, int alto) {
        return Math.max(0, (ancho - Math.min(ancho, alto * 4 / 3)) / 2);
    }

    // Controles del móvil fuera de la demo (0.62): en vertical
    // la barra va arriba, en la franja negra superior que deja
    // la demo 4:3 centrada; en apaisado (pantalla completa) va
    // en vertical en la franja negra izquierda y los discos
    // con el LED en la derecha, mismo criterio que en TV.
    // Antes la barra heredaba CENTER_VERTICAL de la franja TV
    // y salía semitransparente en medio de la demo en vertical
    // (el usuario, 2027-01-02: «sale en medio de la demo»).
    private void colocarControlesMovil(int ancho, int alto) {
        if (esTv || barraControles == null || ancho <= 0 || alto <= 0)
            return;
        boolean apaisado = ancho > alto;
        int franja = franjaTv(ancho, alto);
        // Demo 4:3 dentro de la zona útil (ya sin barras de
        // estado/navegación ni recorte, ver insets en onCreate):
        // en apaisado deja las franjas laterales libres para
        // controles y discos; en vertical, arriba y abajo.
        if (superficie != null) {
            int anchoCaja = apaisado
                    ? Math.min(ancho - 2 * franja, alto * 4 / 3)
                    : Math.min(ancho, alto * 4 / 3);
            FrameLayout.LayoutParams lpS =
                    new FrameLayout.LayoutParams(
                            anchoCaja, anchoCaja * 3 / 4);
            lpS.gravity = Gravity.CENTER;
            superficie.setLayoutParams(lpS);
        }
        barraControles.setOrientation(apaisado
                ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        barraControles.setGravity(apaisado
                ? Gravity.CENTER : Gravity.END);
        FrameLayout.LayoutParams lpB = new FrameLayout.LayoutParams(
                apaisado ? franja
                        : FrameLayout.LayoutParams.MATCH_PARENT,
                apaisado ? FrameLayout.LayoutParams.MATCH_PARENT
                        : FrameLayout.LayoutParams.WRAP_CONTENT);
        lpB.gravity = apaisado
                ? Gravity.LEFT | Gravity.CENTER_VERTICAL
                : Gravity.TOP;
        barraControles.setLayoutParams(lpB);
        // Botones de control a su tamaño, sin pasar de la franja
        // en apaisado en teléfonos casi 4:3.
        float densidadBarra = getResources().getDisplayMetrics().density;
        for (Button b : botonesControl) {
            LinearLayout.LayoutParams lpControl =
                    new LinearLayout.LayoutParams(
                            apaisado ? Math.min(franja,
                                    (int) (56 * densidadBarra))
                                    : (int) (56 * densidadBarra),
                            (int) (48 * densidadBarra));
            lpControl.gravity = Gravity.CENTER;
            b.setLayoutParams(lpControl);
        }
        if (filaDiscos == null || inferiorVista == null
                || raizVista == null) return;
        if (apaisado && filaDiscos.getParent() != raizVista) {
            // Discos+LED a la franja derecha, en vertical.
            inferiorVista.removeView(filaDiscos);
            filaDiscos.setOrientation(LinearLayout.VERTICAL);
            FrameLayout.LayoutParams lpD =
                    new FrameLayout.LayoutParams(franja,
                            FrameLayout.LayoutParams.WRAP_CONTENT);
            lpD.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
            raizVista.addView(filaDiscos, lpD);
        } else if (!apaisado
                && filaDiscos.getParent() != inferiorVista) {
            // De vuelta a la fila inferior, encima del teclado.
            // Parámetros explícitos: si no, la fila hereda el
            // ancho de franja del apaisado y los botones de
            // disco se rompen en vertical (medido en el móvil).
            raizVista.removeView(filaDiscos);
            filaDiscos.setOrientation(LinearLayout.HORIZONTAL);
            inferiorVista.addView(filaDiscos, 0,
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT));
        } else if (apaisado) {
            FrameLayout.LayoutParams lpD = (FrameLayout.LayoutParams)
                    filaDiscos.getLayoutParams();
            if (lpD.width != franja) {
                lpD.width = franja;
                filaDiscos.setLayoutParams(lpD);
            }
        }
        // Botones de disco uniformes y de tamaño normal en ambas
        // orientaciones (0.62/0.63): mismo alto siempre y ancho
        // acotado a 120dp. Antes en vertical repartían el ancho
        // con peso 1 y un solo disco ocupaba todo el ancho como
        // un botón gigante verde (captura de el usuario, 2027-01-02);
        // en apaisado ocupaban toda la franja, igual de grandes
        // en teléfonos anchos. Ahora el grupo va centrado, con
        // el LED a la izquierda de Disco 1 en vertical.
        float densidad = getResources().getDisplayMetrics().density;
        int altoBoton = (int) (68 * densidad);
        int anchoMax = (int) (120 * densidad);
        int numDiscos = Math.max(1, botonesDisco.size());
        int anchoBoton = apaisado
                ? Math.min(anchoMax, Math.max(0, franja - (int) (8 * densidad)))
                : Math.min(anchoMax, Math.max(0,
                        (ancho - (int) (44 * densidad)) / numDiscos));
        filaDiscos.setGravity(Gravity.CENTER);
        for (Button b : botonesDisco) {
            LinearLayout.LayoutParams lpBoton =
                    new LinearLayout.LayoutParams(anchoBoton, altoBoton);
            lpBoton.gravity = Gravity.CENTER;
            b.setLayoutParams(lpBoton);
        }
        if (ledDisco != null) {
            LinearLayout.LayoutParams lpLed = apaisado
                    ? new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT)
                    : new LinearLayout.LayoutParams(
                            (int) (36 * densidad), altoBoton);
            lpLed.gravity = Gravity.CENTER;
            ledDisco.setGravity(Gravity.CENTER);
            ledDisco.setLayoutParams(lpLed);
        }
    }

    // Demo centrada entre las franjas, sin que nada la tape: con
    // teclado/mando abiertos se encoge al hueco que queda encima.
    private void ajustarDemo() {
        if (!esTv || raizVista == null || superficie == null) return;
        int ancho = raizVista.getWidth(), alto = raizVista.getHeight();
        if (ancho <= 0 || alto <= 0) {
            raizVista.post(this::ajustarDemo);
            return;
        }
        int franja = franjaTv(ancho, alto);
        int ocupado = 0;
        if (teclado != null && teclado.getVisibility() == View.VISIBLE)
            ocupado += teclado.getHeight();
        if (mandoVista != null
                && mandoVista.getVisibility() == View.VISIBLE)
            ocupado += mandoVista.getHeight();
        int altoLibre = Math.max(120, alto - ocupado);
        int anchoCaja = Math.min(ancho - 2 * franja, altoLibre * 4 / 3);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                anchoCaja, anchoCaja * 3 / 4);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.leftMargin = (ancho - anchoCaja) / 2;
        lp.topMargin = Math.max(0, (altoLibre - anchoCaja * 3 / 4) / 2);
        superficie.setLayoutParams(lp);
        // Franjas laterales a su ancho real, por si el tamaño de
        // ventana al crear no era aún el definitivo.
        if (barraControles != null) {
            FrameLayout.LayoutParams lpB = (FrameLayout.LayoutParams)
                    barraControles.getLayoutParams();
            if (lpB.width != franja) {
                lpB.width = franja;
                barraControles.setLayoutParams(lpB);
            }
        }
        if (filaDiscos != null) {
            FrameLayout.LayoutParams lpD = (FrameLayout.LayoutParams)
                    filaDiscos.getLayoutParams();
            if (lpD.width != franja) {
                lpD.width = franja;
                filaDiscos.setLayoutParams(lpD);
            }
        }
    }
    private boolean enfocarPrimero(View v) {
        if (v instanceof Button) return v.requestFocus();
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                if (enfocarPrimero(g.getChildAt(i))) return true;
        }
        return false;
    }

    private void pintarBotonesDisco() {
        filaDiscos.removeAllViews();
        botonesDisco.clear();
        if (!discoCompleto || nombresDiscos.length < 1) return;
        // LED verde de actividad de disco (0.45), a la izquierda
        // de Disco 1: lo enciende la señal LED real del núcleo
        // VICE (unidad 1541 leyendo), no un parpadeo decorativo.
        ledDisco = new android.widget.TextView(this);
        ledDisco.setText("●");
        ledDisco.setTextSize(22);
        ledDisco.setTextColor(0xFF1B3A1B);
        ledDisco.setPadding(10, 0, 2, 0);
        ledDisco.setContentDescription("Actividad de disco");
        if (!esTv) filaDiscos.addView(ledDisco);
        // Orden numérico en pantalla aunque el arranque rote los
        // discos (antes se veía Disco 2, Disco 3, Disco 1).
        java.util.List<Integer> orden = new java.util.ArrayList<>();
        for (int i = 0; i < nombresDiscos.length; i++) orden.add(i);
        orden.sort((a, b) -> {
            int na = numeroDisco(nombresDiscos[a]);
            int nb = numeroDisco(nombresDiscos[b]);
            return Integer.compare(na, nb);
        });
        for (int oi = 0; oi < orden.size(); oi++) {
            final int i = orden.get(oi);
            final int indice = i;
            Button b = new Button(this);
            // Todos los discos iguales, en TV (el usuario, 2027-01-01)
            // y también en móvil (0.62, el usuario con foto: «DISCO 1
            // en horizontal y DISCO 2 estrecho con texto partido,
            // desalineados»): icono de disco encima y nombre
            // debajo sin partir, centrado, mismo tamaño para
            // todos (ver aplicarTamanoBotonesDiscoMovil).
            b.setText("💾\n" + nombresDiscos[i].split(" · ")[0]
                    .toUpperCase());
            b.setTextSize(esTv ? 16 : 14);
            b.setGravity(Gravity.CENTER);
            b.setPadding(4, 8, 4, 8);
            b.setMaxLines(2);
            b.setEllipsize(null);
            focoVisible(b);
            b.setOnClickListener(v -> {
                // Cambio en caliente y warp breve para la carga de
                // la siguiente parte sin petardeo ni espera.
                new Thread(() -> {
                    // Serializado con retro_run: cambiar el disco
                    // mientras el bucle principal ejecutaba el
                    // núcleo crasheó en el móvil de pruebas (SIGSEGV en
                    // libvice al pulsar DISCO 3, 0.39).
                    enWarp = true;
                    synchronized (cerrojoNucleo) {
                        nativoCambiarDisco(indice);
                    }
                    warpHastaMusica(20000);
                    runOnUiThread(this::marcarDiscoActivo);
                }).start();
            });
            b.setTag(indice);
            b.setId(View.generateViewId());
            botonesDisco.add(b);
            if (esTv) {
                // Misma fila para todos: columna del LED (solo
                // Disco 1 lo lleva, los demás un hueco del mismo
                // ancho) y botón del mismo tamaño y alineación.
                float densidad = getResources().getDisplayMetrics()
                        .density;
                int anchoLed = (int) (44 * densidad);
                int altoBoton = (int) (76 * densidad);
                LinearLayout fila = new LinearLayout(this);
                fila.setOrientation(LinearLayout.HORIZONTAL);
                fila.setGravity(Gravity.CENTER_VERTICAL);
                if (oi == 0) {
                    // LED a la izquierda de Disco 1, dentro de la
                    // franja derecha, como hasta ahora.
                    ledDisco.setGravity(Gravity.CENTER);
                    fila.addView(ledDisco,
                            new LinearLayout.LayoutParams(anchoLed,
                                    LinearLayout.LayoutParams
                                            .WRAP_CONTENT));
                } else {
                    View hueco = new View(this);
                    fila.addView(hueco,
                            new LinearLayout.LayoutParams(anchoLed, 1));
                }
                fila.addView(b, new LinearLayout.LayoutParams(
                        0, altoBoton, 1f));
                filaDiscos.addView(fila,
                        new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT));
            } else {
                // Móvil en vertical: todos del mismo ancho acotado
                // (máx. 120dp, 0.63: con peso 1 un solo disco
                // ocupaba todo el ancho) y alto; el LED queda a
                // la izquierda de Disco 1 y el grupo centrado. Al
                // girar se reajustan en colocarControlesMovil.
                android.util.DisplayMetrics dm =
                        getResources().getDisplayMetrics();
                int anchoBoton = Math.min((int) (120 * dm.density),
                        Math.max(0, (dm.widthPixels
                                - (int) (44 * dm.density))
                                / Math.max(1, nombresDiscos.length)));
                LinearLayout.LayoutParams lpBoton =
                        new LinearLayout.LayoutParams(anchoBoton,
                                (int) (68 * dm.density));
                lpBoton.gravity = Gravity.CENTER;
                filaDiscos.addView(b, lpBoton);
            }
        }
        if (!esTv && ledDisco != null) {
            // LED centrado en vertical junto a Disco 1.
            LinearLayout.LayoutParams lpLed =
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.MATCH_PARENT);
            lpLed.gravity = Gravity.CENTER_VERTICAL;
            ledDisco.setGravity(Gravity.CENTER);
            ledDisco.setLayoutParams(lpLed);
        }
        if (esTv && !botonesDisco.isEmpty()) {
            // Cruceta entre franjas: controles ->(derecha) discos,
            // discos ->(izquierda) controles, y vertical en cada
            // columna. Foco siempre visible (focoVisible).
            for (Button c : botonesControl)
                c.setNextFocusRightId(botonesDisco.get(0).getId());
            for (int i = 0; i < botonesDisco.size(); i++) {
                Button b = botonesDisco.get(i);
                b.setNextFocusLeftId(botonTeclado.getId());
                if (i > 0) b.setNextFocusUpId(
                        botonesDisco.get(i - 1).getId());
                if (i + 1 < botonesDisco.size()) b.setNextFocusDownId(
                        botonesDisco.get(i + 1).getId());
            }
        }
        marcarDiscoActivo();
    }
    private int numeroDisco(String nombre) {
        // «Disco 2 · fichero.d64» -> 2
        try {
            return Integer.parseInt(
                    nombre.replaceAll("^[^0-9]*([0-9]+).*", "$1"));
        } catch (Exception e) { return 99; }
    }
    private void marcarDiscoActivo() {
        int actual = nativoDiscoActual();
        for (int i = 0; i < botonesDisco.size(); i++)
            botonesDisco.get(i).setTextColor(
                    (Integer) botonesDisco.get(i).getTag() == actual
                            ? Color.GREEN : Color.WHITE);
    }

    private void crearAudio() {
        int tasa = 44100;
        int min = AudioTrack.getMinBufferSize(tasa,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        // ~400 ms de buffer total; el nivel de trabajo lo fija
        // la ceba (NIVEL_AUDIO) y el control de ritmo.
        int tamano = Math.max(min, tasa * 4 * 40 / 100);
        audio = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(tasa)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build())
                .setBufferSizeInBytes(tamano)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        audio.play();
        // Tasa nativa de salida y tamaño real del buffer: si el
        // núcleo genera a otra tasa, Android remuestrea y se nota.
        android.media.AudioManager am = (android.media.AudioManager)
                getSystemService(AUDIO_SERVICE);
        Log.i(TAG, "AudioTrack tasa=" + tasa + " minBuffer=" + min
                + " buffer=" + tamano
                + " tasaNativa=" + (am != null ? am.getProperty(
                        android.media.AudioManager
                                .PROPERTY_OUTPUT_SAMPLE_RATE) : "?")
                + " bufferFrames=" + audio.getBufferSizeInFrames()
                + " framesPorBuffer=" + (am != null ? am.getProperty(
                        android.media.AudioManager
                                .PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
                        : "?"));
    }

    private String opcionesNucleo() {
        // Mismas decisiones que la vía WASM: 1541 real solo en disco
        // completo, FastSID en disco (ReSID vía rápida), 44100 Hz
        // (tasa nativa del móvil de pruebas), teclado físico directo al núcleo.
        StringBuilder sb = new StringBuilder();
        sb.append("vice_drive_true_emulation=")
          .append(discoCompleto ? "enabled" : "disabled").append('\n');
        sb.append("vice_autoloadwarp=")
          .append("enabled").append('\n');
        sb.append("vice_autostart=enabled\n");
        sb.append("vice_warp_boost=enabled\n");
        sb.append("vice_sid_engine=ReSID\n");
        sb.append("vice_resid_sampling=resampling\n");
        sb.append("vice_sound_sample_rate=44100\n");
        sb.append("vice_drive_sound_emulation=disabled\n");
        sb.append("vice_physical_keyboard_pass_through=enabled\n");
        sb.append("vice_borders=full\n");
        // Sin fichero de paleta externa: con ella activa y sin
        // fichero en el directorio de sistema, todo salía negro
        // (medido en el móvil de pruebas). Paleta interna calculada.
        sb.append("vice_external_palette=disabled\n");
        return sb.toString();
    }

    private void arrancarEmulador() {
        String rutaDemo = getIntent().getStringExtra("ruta");
        String rutaNucleo = new File(getApplicationInfo().nativeLibraryDir,
                "libvice_x64_libretro_android.so").getAbsolutePath();
        File dirSistema = new File(getFilesDir(), "sistema");
        File dirGuardado = new File(getFilesDir(), "guardado");
        dirSistema.mkdirs(); dirGuardado.mkdirs();
        corriendo = true;
        inicioMs = System.currentTimeMillis();
        hiloEmu = new Thread(() -> {
            boolean ok = nativoIniciar(rutaNucleo, rutaDemo,
                    dirSistema.getAbsolutePath(),
                    dirGuardado.getAbsolutePath(), opcionesNucleo(),
                    bufferVideo, ANCHO_BUF, ALTO_BUF, bufferAudio);
            Log.i(TAG, "nativoIniciar=" + ok + " demo=" + rutaDemo);
            if (!ok) {
                runOnUiThread(() -> diag.setText(
                        "No se pudo arrancar el núcleo nativo"));
                return;
            }
            runOnUiThread(this::marcarDiscoActivo);
            android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
            if (discoCompleto) warpHastaMusica(30000);
            else {
                warpFinMs = System.currentTimeMillis();
                cebarAudio();
            }
            // Bucle principal: el audio bloqueante marca el ritmo;
            // pintar tras cada frame.
            long previoNs = 0;
            final long periodoBaseNs = 19950124L; // 50,125 Hz PAL
            long siguienteNs = 0;
            double nivelSuave = NIVEL_AUDIO;
            while (corriendo) {
                // Durante el warp de cambio de disco corre otro
                // hilo: retro_run no es reentrante (crasheó en el
                // móvil de pruebas al cambiar de disco sin pausar este bucle).
                if (enWarp) {
                    try { Thread.sleep(20); } catch (Exception ex) {}
                    previoNs = 0;
                    siguienteNs = 0;
                    continue;
                }
                if (siguienteNs == 0)
                    siguienteNs = System.nanoTime();
                // Control de deriva: si el buffer de audio crece,
                // el reloj del aparato va más lento que el nuestro
                // y alargamos el periodo un pelo (máx ±0,8 %);
                // si se vacía, lo acortamos para recuperar nivel.
                if (audio != null) {
                    long cabeza = audio.getPlaybackHeadPosition()
                            & 0xffffffffL;
                    long nivel = estEscritos - cabeza;
                    nivelSuave = nivelSuave * 0.95 + nivel * 0.05;
                    double error = (nivelSuave - NIVEL_AUDIO)
                            / (double) NIVEL_AUDIO;
                    if (error > 1) error = 1;
                    if (error < -1) error = -1;
                    siguienteNs += (long) (periodoBaseNs
                            * (1.0 + 0.008 * error));
                } else {
                    siguienteNs += periodoBaseNs;
                }
                long esperaNs = siguienteNs - System.nanoTime();
                if (esperaNs > 600000) {
                    java.util.concurrent.locks.LockSupport
                            .parkNanos(esperaNs - 400000);
                }
                while (System.nanoTime() < siguienteNs) {
                    // Giro corto final: parkNanos se pasa de largo
                    // y ese exceso sería jitter visible.
                    Thread.yield();
                }
                if (System.nanoTime() - siguienteNs
                        > periodoBaseNs * 2) {
                    // Tirón gordo (giro, carga): resincronizar sin
                    // ráfaga de recuperación, que es el stutter.
                    siguienteNs = System.nanoTime();
                }
                long t0 = System.nanoTime();
                synchronized (cerrojoNucleo) {
                    nativoFrame();
                }
                long t1 = System.nanoTime();
                pintar();
                long t2 = System.nanoTime();
                // Pacing: intervalo entre presentaciones y coste
                // de cada fase, para cazar el tirón de ~5 s.
                if (previoNs > 0) {
                    long intervaloUs = (t2 - previoNs) / 1000;
                    long frameUs = (t1 - t0) / 1000;
                    long pintarUs = (t2 - t1) / 1000;
                    estN++; estSumaUs += intervaloUs;
                    if (intervaloUs > estMaxUs) estMaxUs = intervaloUs;
                    if (intervaloUs > 24000) estMas24++;
                    if (intervaloUs > 30000) estMas30++;
                    if (intervaloUs > 40000) estMas40++;
                    if (pintarUs > estPintarMaxUs)
                        estPintarMaxUs = pintarUs;
                    if (frameUs > estFrameMaxUs)
                        estFrameMaxUs = frameUs;
                    estFrameSumaUs += frameUs;
                    estPintarSumaUs += pintarUs;
                    if (intervaloUs > 26000) {
                        synchronized (estTirones) {
                            if (estTirones.length() < 400)
                                estTirones.append(String.format(
                                        "%.1f(f%.1f/p%.1f) ",
                                        intervaloUs / 1000.0,
                                        frameUs / 1000.0,
                                        pintarUs / 1000.0));
                        }
                    }
                }
                previoNs = t2;
            }
        });
        hiloEmu.start();
    }

    // Warp de carga: frames sin freno ni audio hasta que la demo
    // suena de forma sostenida (música = parte cargada) o tope.
    // Se pinta de vez en cuando para ver el progreso.
    private void warpHastaMusica(long maxFrames) {
        enWarp = true;
        // Audio en pausa durante el warp: si no, el AudioTrack
        // suena en vacío y acumula underruns (276 medidos) aunque
        // en régimen no haya ni uno.
        if (audio != null) audio.pause();
        nativoWarp(true);
        long f0 = nativoFrames();
        int sonando = 0, estable = 0;
        long hashPrevio = 0;
        long t0 = System.currentTimeMillis();
        while (corriendo && nativoFrames() - f0 < maxFrames) {
            synchronized (cerrojoNucleo) {
                nativoFrame();
            }
            long f = nativoFrames();
            if (f % 25 == 0) {
                pintar();
                // Salir del warp al sonar la música: el brillo no
                // vale, la pantalla BASIC de carga ya es brillante
                // y salía a los 500 frames (medido en el móvil de pruebas).
                if (nativoRms() > 0.02 && f - f0 > 400) {
                    if (++sonando >= 4) break;
                } else sonando = 0;
                // Imagen estable y silenciosa = prompt de cambio
                // de disco o espera de tecla: salir del warp.
                long hash = nativoHashFrame();
                if (hash == hashPrevio && f - f0 > 1000
                        && nativoBrillo() > 0.0005) {
                    if (++estable >= 40) break;
                } else estable = 0;
                hashPrevio = hash;
                if (f % 500 == 0)
                    Log.i(TAG, "warp frames=" + f + " rms="
                            + String.format("%.3f", nativoRms())
                            + " brillo=" + String.format("%.3f", nativoBrillo())
                            + " ms=" + (System.currentTimeMillis() - t0));
            }
        }
        nativoWarp(false);
        cebarAudio();
        if (audio != null) audio.play();
        enWarp = false;
        if (warpFinMs == 0) {
            warpFinMs = System.currentTimeMillis();
            framesWarpFin = nativoFrames();
        }
        Log.i(TAG, "warp fin frames=" + nativoFrames()
                + " ms=" + (System.currentTimeMillis() - t0)
                + " rms=" + String.format("%.3f", nativoRms()));
        pintar();
    }

    private final Paint pintura = new Paint();

    // Publica el frame en un buzón de un solo hueco (0.40): el
    // bucle del emulador solo copia píxeles y avisa; quien espera
    // a lockCanvas es el hilo pintor. Antes lockCanvas bloqueaba
    // el bucle de vez en cuando (picos de pintado de 12,7 ms e
    // intervalos de 31,6 ms medidos en el móvil de pruebas) y eso era stutter
    // de imagen y riesgo para el audio. Si el pintor va tarde,
    // se salta al frame más reciente: a 50 Hz sobre pantalla de
    // 60 Hz algún frame se repite/salta igual por vsync.
    private void pintar() {
        synchronized (cerrojoVideo) {
            bufferVideo.rewind();
            bitmap.copyPixelsFromBuffer(bufferVideo);
            framePendiente = true;
            cerrojoVideo.notify();
        }
    }

    private void arrancarPintor() {
        hiloPintor = new Thread(() -> {
            while (corriendo || framePendiente) {
                Bitmap aPintar;
                synchronized (cerrojoVideo) {
                    while (!framePendiente && corriendo) {
                        try { cerrojoVideo.wait(100); }
                        catch (InterruptedException e) { return; }
                    }
                    if (!framePendiente) break;
                    // Intercambio de bitmaps: el emulador sigue
                    // escribiendo en el otro mientras pintamos.
                    Bitmap tmp = bitmap;
                    bitmap = bitmapPintar;
                    bitmapPintar = tmp;
                    aPintar = bitmapPintar;
                    framePendiente = false;
                }
                SurfaceHolder holder = superficie.getHolder();
                Canvas canvas = null;
                try {
                    canvas = holder.lockCanvas();
                    if (canvas == null) continue;
                    // Superficie 384x272: SurfaceFlinger la escala
                    // a la caja de la vista sin deformar.
                    pintura.setFilterBitmap(false);
                    canvas.drawBitmap(aPintar, 0, 0, pintura);
                } catch (Exception e) {
                    // Superficie no lista (giro): siguiente frame.
                } finally {
                    if (canvas != null)
                        holder.unlockCanvasAndPost(canvas);
                }
            }
        });
        hiloPintor.start();
    }

    // Pantalla completa: apaisado inmersivo, como en la 0.11.
    private void alternarCompleta() {
        completa = !completa;
        View decor = getWindow().getDecorView();
        if (completa) {
            setRequestedOrientation(
                    ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                        .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController ctrl =
                        decor.getWindowInsetsController();
                if (ctrl != null) {
                    ctrl.hide(WindowInsets.Type.systemBars());
                    ctrl.setSystemBarsBehavior(WindowInsetsController
                            .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            }
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
            diag.setVisibility(View.GONE);
        } else {
            setRequestedOrientation(esTv
                    ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            if (Build.VERSION.SDK_INT >= 30) {
                getWindow().setDecorFitsSystemWindows(true);
                WindowInsetsController ctrl =
                        decor.getWindowInsetsController();
                if (ctrl != null) ctrl.show(WindowInsets.Type.systemBars());
            }
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            diag.setVisibility(View.GONE);
        }
        // Al entrar/salir de pantalla completa cambian los
        // insets: que la raíz se recolque en la zona segura.
        if (!esTv && raizVista != null) raizVista.requestApplyInsets();
    }

    @Override
    public void onConfigurationChanged(
            android.content.res.Configuration nueva) {
        super.onConfigurationChanged(nueva);
        if (esTv) {
            if (raizVista != null) raizVista.post(this::ajustarDemo);
            return;
        }
        // Controles, demo y discos a su franja según la
        // orientación (0.62), con el tamaño útil de la raíz ya
        // sin barras ni recorte (insets, 0.63). Se pide de nuevo
        // la aplicación de insets por si al girar cambian, y se
        // repite al asentarse el tamaño real de la raíz.
        if (raizVista != null) {
            raizVista.requestApplyInsets();
            raizVista.post(() -> colocarControlesMovil(
                    raizVista.getWidth() - raizVista.getPaddingLeft()
                            - raizVista.getPaddingRight(),
                    raizVista.getHeight() - raizVista.getPaddingTop()
                            - raizVista.getPaddingBottom()));
        }
    }

    // Mando de Android TV (0.46): con teclado/mando en pantalla la
    // cruceta navega la interfaz; sin ellos, la cruceta es el
    // joystick puerto 2 y OK el fuego. MENU alterna el teclado.
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int codigo = e.getKeyCode();
        boolean abajo = e.getAction() == KeyEvent.ACTION_DOWN;
        if (codigo == KeyEvent.KEYCODE_MENU && abajo) {
            alternar(teclado);
            return true;
        }
        // Teclado o panel joystick abiertos, o foco en un botón:
        // cruceta de interfaz, para poder enfocar cada botón del
        // panel y pulsarlo con OK (el usuario, 2027-01-01: con el panel
        // abierto la cruceta iba directa al joystick puerto 2 y
        // ningún botón del panel se podía pulsar, a diferencia del
        // teclado). Sin paneles y sin foco en botones, la cruceta
        // sigue siendo el joystick puerto 2 y OK el fuego.
        boolean interfaz = teclado.getVisibility() == View.VISIBLE
                || mandoVista.getVisibility() == View.VISIBLE
                || getCurrentFocus() instanceof Button;
        if (!interfaz && esTv) {
            int bit = -1;
            if (codigo == KeyEvent.KEYCODE_DPAD_UP) bit = 4;
            else if (codigo == KeyEvent.KEYCODE_DPAD_DOWN) bit = 5;
            else if (codigo == KeyEvent.KEYCODE_DPAD_LEFT) bit = 6;
            else if (codigo == KeyEvent.KEYCODE_DPAD_RIGHT) bit = 7;
            else if (codigo == KeyEvent.KEYCODE_DPAD_CENTER
                    || codigo == KeyEvent.KEYCODE_ENTER
                    || codigo == KeyEvent.KEYCODE_BUTTON_A) bit = 8;
            else if (codigo == KeyEvent.KEYCODE_SPACE) {
                nativoTecla(32, abajo);
                return true;
            }
            if (bit >= 0) {
                if (abajo) mascaraMandoRemoto |= (1 << bit);
                else mascaraMandoRemoto &= ~(1 << bit);
                nativoMando(mascaraMandoRemoto);
                return true;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    public void onBackPressed() {
        if (teclado.getVisibility() == View.VISIBLE) {
            teclado.setVisibility(View.GONE);
            if (esTv) {
                ajustarDemo();
                botonTeclado.requestFocus();
            }
        } else if (mandoVista.getVisibility() == View.VISIBLE) {
            mandoVista.setVisibility(View.GONE);
            if (esTv) {
                ajustarDemo();
                // Atrás cierra el panel y devuelve el foco al
                // botón joystick de la franja izquierda.
                if (botonMando != null) botonMando.requestFocus();
            }
        }
        else if (completa && !esTv) alternarCompleta();
        else finish();
    }

    @Override
    protected void onDestroy() {
        corriendo = false;
        synchronized (cerrojoVideo) { cerrojoVideo.notifyAll(); }
        if (hiloEmu != null) {
            try { hiloEmu.join(1500); } catch (Exception ignorado) {}
        }
        if (audio != null) { audio.stop(); audio.release(); audio = null; }
        nativoCerrar();
        super.onDestroy();
    }

    // Teclado C64 en pantalla (oculto por defecto). Códigos RETROK_*.
    // SHIFT/CTRL/C= conmutables; resto momentáneo con repetición no
    // necesaria: la pulsación dura mientras se toca.
    private LinearLayout crearTeclado() {
        // {etiqueta, códigoRetro} por filas, distribución C64.
        Object[][][] filas = {
            {{"F1",282},{"F3",284},{"F5",286},{"F7",288},
             {"RESTORE",280},{"CLR",278},{"DEL",8},{"STOP",27}},
            {{"←",96},{"1",49},{"2",50},{"3",51},{"4",52},{"5",53},
             {"6",54},{"7",55},{"8",56},{"9",57},{"0",48},{"+",61},
             {"-",45},{"£",92},{"HOME",278}},
            {{"Q",113},{"W",119},{"E",101},{"R",114},{"T",116},
             {"Y",121},{"U",117},{"I",105},{"O",111},{"P",112},
             {"@",91},{"*",93},{"↑",273}},
            {{"A",97},{"S",115},{"D",100},{"F",102},{"G",103},
             {"H",104},{"J",106},{"K",107},{"L",108},{":",59},
             {";",59},{"=",61},{"RETURN",13}},
            {{"Z",122},{"X",120},{"C",99},{"V",118},{"B",98},
             {"N",110},{"M",109},{",",44},{".",46},{"/",47},
             {"↓",274},{"→",275}},
            {{"CTRL",305},{"C=",306},{"SHIFT",304},{"SPACE",32},
             {"←",276},{"↑",273}},
        };
        LinearLayout g = new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackgroundColor(0xCC222222);
        for (Object[][] fila : filas) {
            LinearLayout filaVista = new LinearLayout(this);
            filaVista.setOrientation(LinearLayout.HORIZONTAL);
            for (Object[] tecla : fila) {
                String etiqueta = (String) tecla[0];
                int codigo = (Integer) tecla[1];
                Button b = new Button(this);
                b.setText(etiqueta);
                // Etiquetas largas (RESTORE/RETURN) más pequeñas y
                // en una línea: antes se cortaban («RETU RN»).
                b.setTextSize(etiqueta.length() > 4 ? 8 : 10);
                b.setSingleLine(true);
                b.setMinWidth(0); b.setMinimumWidth(0);
                b.setPadding(1, 6, 1, 6);
                focoVisible(b);
                // SHIFT/CTRL/C= conmutan. STOP retiene solo unos
                // segundos (0.44): hace falta para el combo
                // STOP+RESTORE a un dedo, pero antes quedaba
                // pulsado para siempre y parecía teclado muerto.
                boolean conmutable = codigo == 304 || codigo == 305
                        || codigo == 306;
                if (codigo == 27) {
                    final boolean[] activa = {false};
                    final android.os.Handler temporizador =
                            new android.os.Handler(
                                    android.os.Looper.getMainLooper());
                    final Runnable soltar = () -> {
                        if (activa[0]) {
                            activa[0] = false;
                            nativoTecla(27, false);
                            b.setTextColor(Color.WHITE);
                        }
                    };
                    b.setOnClickListener(v -> {
                        temporizador.removeCallbacks(soltar);
                        activa[0] = !activa[0];
                        nativoTecla(27, activa[0]);
                        b.setTextColor(activa[0]
                                ? Color.GREEN : Color.WHITE);
                        if (activa[0])
                            temporizador.postDelayed(soltar, 4000);
                    });
                } else if (conmutable) {
                    final boolean[] activa = {false};
                    b.setOnClickListener(v -> {
                        activa[0] = !activa[0];
                        nativoTecla(codigo, activa[0]);
                        b.setTextColor(activa[0]
                                ? Color.GREEN : Color.WHITE);
                    });
                } else {
                    b.setOnTouchListener((v, e) -> {
                        // Respuesta visual al tocar (0.42): sin
                        // ella la tecla parecía muerta aunque el
                        // núcleo recibiera la pulsación.
                        if (e.getAction() == MotionEvent.ACTION_DOWN) {
                            nativoTecla(codigo, true);
                            b.setTextColor(Color.GREEN);
                        } else if (e.getAction() == MotionEvent.ACTION_UP
                                || e.getAction()
                                        == MotionEvent.ACTION_CANCEL) {
                            nativoTecla(codigo, false);
                            b.setTextColor(Color.WHITE);
                        }
                        return true;
                    });
                    // OK del mando (Android TV): pulsación breve,
                    // el OnTouch solo responde al dedo.
                    b.setOnClickListener(v -> {
                        nativoTecla(codigo, true);
                        b.setTextColor(Color.GREEN);
                        b.postDelayed(() -> {
                            nativoTecla(codigo, false);
                            b.setTextColor(Color.WHITE);
                        }, 220);
                    });
                }
                // RETURN/HOME/SPACE más anchas, como en el C64
                // real; si no, la etiqueta se corta por la derecha.
                float peso = etiqueta.equals("RETURN") ? 1.7f
                        : etiqueta.equals("HOME") ? 1.3f
                        : etiqueta.equals("SPACE") ? 1.7f : 1f;
                LinearLayout.LayoutParams lpB =
                        new LinearLayout.LayoutParams(0,
                                LinearLayout.LayoutParams.WRAP_CONTENT, peso);
                filaVista.addView(b, lpB);
            }
            g.addView(filaVista);
        }
        return g;
    }

    // Mando puerto 2 (oculto por defecto): cruceta + fuego.
    // Bits RETRO_DEVICE_ID_JOYPAD_*: B0 Y1 SELECT2 START3 UP4
    // DOWN5 LEFT6 RIGHT7 A8 X9 L10 R11.
    private LinearLayout crearMando() {
        LinearLayout fila = new LinearLayout(this);
        fila.setOrientation(LinearLayout.HORIZONTAL);
        fila.setGravity(Gravity.CENTER);
        fila.setBackgroundColor(0x88222222);
        Object[][] botones = {
            {"◀", 6}, {"▲", 4}, {"▼", 5}, {"▶", 7}, {"● FUEGO", 8},
        };
        final int[] mascara = {0};
        List<Button> lista = new ArrayList<>();
        for (Object[] par : botones) {
            Button b = new Button(this);
            b.setId(View.generateViewId());
            b.setText((String) par[0]);
            b.setTextSize(18);
            focoVisible(b);
            int bit = (Integer) par[1];
            b.setOnTouchListener((v, e) -> {
                if (e.getAction() == MotionEvent.ACTION_DOWN)
                    mascara[0] |= (1 << bit);
                else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL)
                    mascara[0] &= ~(1 << bit);
                nativoMando(mascara[0]);
                return true;
            });
            // OK del mando de TV (0.59): cada botón del panel,
            // direcciones y FUEGO, se pulsa de verdad en el
            // núcleo con una pulsación breve, igual que las
            // teclas del teclado C64. Antes solo respondía al
            // dedo (OnTouch) y con el mando no se podía pulsar
            // ningún botón (el usuario, 2027-01-01).
            b.setOnClickListener(v -> {
                mascara[0] |= (1 << bit);
                nativoMando(mascara[0]);
                Log.i(TAG, "JOYSTICK panel bit=" + bit
                        + " mascara=" + mascara[0]);
                b.setTextColor(Color.GREEN);
                b.postDelayed(() -> {
                    mascara[0] &= ~(1 << bit);
                    nativoMando(mascara[0]);
                    b.setTextColor(Color.WHITE);
                }, 220);
            });
            lista.add(b);
            fila.addView(b);
        }
        // Cruceta explícita entre los botones del panel: izquierda
        // y derecha recorren ◀ ▲ ▼ ▶ FUEGO sin saltar a las
        // franjas laterales.
        for (int i = 0; i < lista.size(); i++) {
            if (i > 0) lista.get(i).setNextFocusLeftId(
                    lista.get(i - 1).getId());
            if (i + 1 < lista.size()) lista.get(i).setNextFocusRightId(
                    lista.get(i + 1).getId());
        }
        return fila;
    }
}
