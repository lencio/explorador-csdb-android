// Explorador CSDb para Android — LencioAsimov, con la ayuda de Muse.
//
// App nativa mínima: una WebView que carga la página del explorador
// desde los assets del APK (https://appassets.androidplatform.net/
// assets/index.html, servida por interceptación, sin red) y un puente
// nativo para csdb.dk: la página pide /proxy?u=<url> y este código
// hace la petición HTTPS de verdad, así no hay problema de CORS como
// en el navegador. Solo se permite el dominio csdb.dk, con ritmo
// prudente (>=3 s entre peticiones), igual que la app de escritorio.
// El emulador (EmulatorJS + núcleo VICE) va en assets/data: emular
// no necesita red. Permisos: solo INTERNET. Sin cuentas ni rastreo.
package es.lencioasimov.exploradorcsdb;

import android.app.Activity;
import android.app.UiModeManager;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.webkit.ValueCallback;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.JavascriptInterface;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

public class MainActivity extends Activity {

    // Host ficticio desde el que se sirven los assets: la página cree
    // estar en un origen https normal y las rutas relativas funcionan.
    private static final String HOST_ASSETS = "appassets.androidplatform.net";
    // La página se sirve desde un mini-servidor HTTP en 127.0.0.1 con
    // cabeceras COOP/COEP: por interceptación de assets la WebView no
    // concede aislamiento cross-origin (medido en el móvil de pruebas 2026-12-30:
    // crossOriginIsolated=false, SharedArrayBuffer undefined) y sin
    // eso el núcleo WASM con hilos de EmulatorJS ni arranca. Servida
    // por HTTP local (contexto seguro) sí puede aislarse y usar
    // hilos, que es lo que necesita para ir a velocidad real.
    private String urlInicio =
            "https://" + HOST_ASSETS + "/assets/index.html";
    private static final String AGENTE =
            "ExploradorCSDb-Android/0.11 (LencioAsimov)";

    private WebView web;
    // Android TV (0.46): mismo APK; en TV se fuerza apaisado y la
    // página recibe ?tv=1 para foco grande de mando a distancia.
    private boolean esTv;
    // Vista de pantalla completa HTML5 (botón ⛶ del emulador, 0.6):
    // la WebView la entrega en onShowCustomView y hay que mostrarla
    // sobre todo lo demás en modo inmersivo; atrás sale de ella.
    private View vistaCompleta;
    private WebChromeClient.CustomViewCallback respuestaCompleta;
    // Pantalla completa nativa (0.6): la Fullscreen API de elementos
    // no funciona en la WebView de Android (solo la de <video>;
    // comprobado en el móvil de pruebas: requestFullscreen no hacía nada). La
    // página pone la caja del emulador a pantalla completa con CSS
    // y este puente pone la actividad en inmersivo apaisado.
    private boolean completaNativa;
    // Selector de ficheros de la página (abrir demo local).
    private ValueCallback<Uri[]> respuestaFichero;
    private static final int CODIGO_FICHERO = 1;

    // Ritmo prudente con CSDb: última petición y cerrojo para serializar.
    private static long ultimaPeticionCsdb = 0;
    private static final Object CERROJO_CSDB = new Object();

    @Override
    protected void onCreate(Bundle estado) {
        super.onCreate(estado);
        // Prueba automatizada por ADB (0.39): solo con este extra
        // explícito la app se muestra sobre el bloqueo, para poder
        // verificarla sin tocar la pantalla de bloqueo de el usuario.
        // En uso normal no cambia nada.
        if (getIntent().getBooleanExtra("pruebaSobreBloqueo", false)
                && Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        // La pantalla no se apaga mientras se mira/juega una demo.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        UiModeManager ui = (UiModeManager) getSystemService(
                Context.UI_MODE_SERVICE);
        esTv = ui != null && ui.getCurrentModeType()
                == Configuration.UI_MODE_TYPE_TELEVISION;
        if (esTv) setRequestedOrientation(
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);

        web = new WebView(this);
        WebSettings ajustes = web.getSettings();
        ajustes.setJavaScriptEnabled(true);       // la página y el emulador
        ajustes.setDomStorageEnabled(true);       // tema claro/oscuro guardado
        // El sonido de la demo puede arrancar al lanzar, sin toque extra.
        ajustes.setMediaPlaybackRequiresUserGesture(false);
        ajustes.setAllowFileAccess(false);        // todo va por assets
        ajustes.setAllowContentAccess(false);

        web.setWebViewClient(new ClienteWeb());
        web.setWebChromeClient(new WebChromeClient() {
            // <input type="file"> de la página: selector del sistema.
            @Override
            public boolean onShowFileChooser(WebView vista,
                    ValueCallback<Uri[]> respuesta,
                    FileChooserParams parametros) {
                if (respuestaFichero != null) {
                    respuestaFichero.onReceiveValue(null);
                }
                respuestaFichero = respuesta;
                Intent intento = parametros.createIntent();
                try {
                    startActivityForResult(intento, CODIGO_FICHERO);
                } catch (Exception e) {
                    respuestaFichero = null;
                    return false;
                }
                return true;
            }
        });

        web.addJavascriptInterface(new PuenteCompleta(), "AndroidCompleta");
        web.addJavascriptInterface(new PuenteEstado(), "AndroidEstado");
        web.addJavascriptInterface(new PuenteNativo(), "AndroidNativo");
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        setContentView(web);
        arrancarServidorLocal();
        web.loadUrl(urlInicio + (esTv ? "?tv=1" : ""));
        if (esTv) web.requestFocus();
    }

    @Override
    protected void onActivityResult(int codigo, int resultado, Intent datos) {
        super.onActivityResult(codigo, resultado, datos);
        if (codigo == CODIGO_FICHERO && respuestaFichero != null) {
            Uri[] uris = null;
            if (resultado == RESULT_OK && datos != null) {
                Uri uri = datos.getData();
                if (uri != null) uris = new Uri[]{uri};
            }
            respuestaFichero.onReceiveValue(uris);
            respuestaFichero = null;
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle estado) {
        super.onSaveInstanceState(estado);
        web.saveState(estado);
    }

    @Override
    public void onBackPressed() {
        // Atrás sale primero de pantalla completa si está puesta;
        // si no, navega dentro de la página si puede; si no, sale.
        if (completaNativa) {
            // Salir de pantalla completa sin cerrar la app: la página
            // quita la clase CSS y avisa al puente para restaurar.
            web.evaluateJavascript(
                    "window.salirCompleta&&window.salirCompleta()", null);
        } else if (vistaCompleta != null && respuestaCompleta != null) {
            respuestaCompleta.onCustomViewHidden();
        } else if (web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }


    // Puente JS -> nativo para estado persistente (0.13): la página
    // se sirve desde 127.0.0.1 con puerto aleatorio, así que el
    // origen cambia en cada arranque y localStorage se perdía
    // (mes/año volvía a diciembre de 1985 al reabrir/instalar).
    // SharedPreferences sobrevive a cerrar la app y a actualizarla.
    private class PuenteEstado {
        @JavascriptInterface
        public void guardar(String clave, String valor) {
            getSharedPreferences("explorador", MODE_PRIVATE).edit()
                    .putString(clave, valor).apply();
        }
        @JavascriptInterface
        public String leer(String clave) {
            return getSharedPreferences("explorador", MODE_PRIVATE)
                    .getString(clave, "");
        }
    }


    // Puente JS -> emulador nativo (0.37): la página manda la demo
    // ya descargada/descomprimida (base64) y aquí se escriben los
    // ficheros en caché y se abre EmuActivity con el núcleo
    // vice_x64 arm64. Multidisco: se genera la lista .m3u sola.
    private class PuenteNativo {
        @JavascriptInterface
        public void lanzar(String json) {
            try {
                org.json.JSONObject o = new org.json.JSONObject(json);
                boolean discoCompleto = o.optBoolean("discoCompleto");
                org.json.JSONArray discos = o.optJSONArray("discos");
                java.io.File dir = new java.io.File(getCacheDir(),
                        "demo-" + System.currentTimeMillis());
                dir.mkdirs();
                String ruta;
                java.util.List<String> nombres = new java.util.ArrayList<>();
                if (discoCompleto && discos != null && discos.length() > 0) {
                    java.util.Set<String> usados = new java.util.HashSet<>();
                    StringBuilder lista = new StringBuilder();
                    // Orden de arranque: si el primero es disco de
                    // arranque/nota (_0/boot), empezar por el
                    // principal; cargar la nota de Edge of Disgrace
                    // tardaba ~40 s incluso en warp nativo.
                    java.util.List<Integer> orden = new java.util.ArrayList<>();
                    int inicial = 0;
                    if (discos.length() > 1 && discos.getJSONObject(0)
                            .getString("nombre").matches(
                                    "(?i).*(_0|boot|start|intro)[^/]*"))
                        inicial = 1;
                    for (int k = 0; k < discos.length(); k++)
                        orden.add((inicial + k) % discos.length());
                    for (int oi = 0; oi < orden.size(); oi++) {
                        int i = orden.get(oi);
                        org.json.JSONObject d = discos.getJSONObject(i);
                        String nombre = d.getString("nombre")
                                .replaceAll(".*/", "")
                                .replaceAll("[^A-Za-z0-9._-]", "_");
                        if (nombre.isEmpty() || !usados.add(
                                nombre.toLowerCase()))
                            nombre = "disco" + (i + 1) + ".d64";
                        escribir(new java.io.File(dir, nombre),
                                android.util.Base64.decode(
                                        d.getString("datos"),
                                        android.util.Base64.DEFAULT));
                        nombres.add("Disco " + (i + 1) + " · " + nombre);
                        lista.append(nombre).append('\n');
                    }
                    if (discos.length() > 1) {
                        java.io.File m3u = new java.io.File(dir, "lista.m3u");
                        escribir(m3u, lista.toString().getBytes(
                                StandardCharsets.UTF_8));
                        ruta = m3u.getAbsolutePath();
                    } else {
                        // nombres lleva la etiqueta «Disco 1 · x»;
                        // la ruta es el nombre de fichero tras «· ».
                        String etiqueta = nombres.get(0);
                        String fichero = etiqueta.contains(" · ")
                                ? etiqueta.split(" · ", 2)[1]
                                : etiqueta;
                        ruta = new java.io.File(dir, fichero)
                                .getAbsolutePath();
                    }
                } else {
                    String nombre = o.getString("nombre")
                            .replaceAll(".*/", "")
                            .replaceAll("[^A-Za-z0-9._-]", "_");
                    java.io.File f = new java.io.File(dir, nombre);
                    escribir(f, android.util.Base64.decode(
                            o.getString("datos"),
                            android.util.Base64.DEFAULT));
                    ruta = f.getAbsolutePath();
                }
                Intent intento = new Intent(MainActivity.this,
                        EmuActivity.class);
                intento.putExtra("ruta", ruta);
                intento.putExtra("discoCompleto", discoCompleto);
                intento.putExtra("titulo", o.optString("nombre"));
                intento.putExtra("discos",
                        nombres.toArray(new String[0]));
                // Propaga solo el modo de prueba sobre bloqueo.
                intento.putExtra("pruebaSobreBloqueo",
                        getIntent().getBooleanExtra(
                                "pruebaSobreBloqueo", false));
                runOnUiThread(() -> startActivity(intento));
            } catch (Exception e) {
                android.util.Log.e("ExploradorNativo",
                        "puente lanzar: " + e);
            }
        }
        private void escribir(java.io.File f, byte[] datos)
                throws IOException {
            try (java.io.FileOutputStream s =
                    new java.io.FileOutputStream(f)) { s.write(datos); }
        }
    }

    // Puente JS -> nativo para pantalla completa: inmersivo y
    // apaisado al entrar (la demo 4:3 ocupa casi toda la pantalla);
    // al salir, barras visibles y vuelta a vertical (con sensor, si
    // el móvil está plano se quedaba apaisado: medido en el móvil de pruebas).
    private class PuenteCompleta {
        @JavascriptInterface
        public void alternar(final boolean entrar) {
            runOnUiThread(() -> {
                completaNativa = entrar;
                View decor = getWindow().getDecorView();
                if (entrar) {
                    setRequestedOrientation(
                            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
                    // Inmersivo de verdad (0.10): sin esto la WebView
                    // conservaba la franja de la barra de navegación
                    // a un lado y la demo salía descentrada en el móvil de pruebas
                    // (márgenes medidos 410/253 px). Con decorFits a
                    // false y el controlador de insets, el contenido
                    // ocupa toda la pantalla, notch incluido.
                    if (Build.VERSION.SDK_INT >= 28) {
                        WindowManager.LayoutParams lp =
                                getWindow().getAttributes();
                        lp.layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams
                                .LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        getWindow().setAttributes(lp);
                    }
                    if (Build.VERSION.SDK_INT >= 30) {
                        getWindow().setDecorFitsSystemWindows(false);
                        WindowInsetsController ctrl =
                                decor.getWindowInsetsController();
                        if (ctrl != null) {
                            ctrl.hide(WindowInsets.Type.systemBars());
                            ctrl.setSystemBarsBehavior(
                                WindowInsetsController
                                    .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                        }
                    }
                    decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
                } else {
                    setRequestedOrientation(esTv
                            ? ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            : ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
                    if (Build.VERSION.SDK_INT >= 30) {
                        getWindow().setDecorFitsSystemWindows(true);
                        WindowInsetsController ctrl =
                                decor.getWindowInsetsController();
                        if (ctrl != null) {
                            ctrl.show(WindowInsets.Type.systemBars());
                        }
                    }
                    decor.setSystemUiVisibility(
                            View.SYSTEM_UI_FLAG_VISIBLE);
                }
            });
        }
    }

    // Intercepta assets y el puente /proxy; el resto (capturas de
    // csdb.dk con <img>) lo carga la WebView directamente.
    private class ClienteWeb extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(
                WebView vista, WebResourceRequest peticion) {
            Uri uri = peticion.getUrl();
            if (!HOST_ASSETS.equals(uri.getHost())) return null;
            String ruta = uri.getPath(); // p. ej. /assets/index.html
            if ("/proxy".equals(ruta)) {
                return puenteCsdb(uri);
            }
            if (ruta != null && ruta.startsWith("/assets/")) {
                return servirAsset(ruta.substring("/assets/".length()));
            }
            return respuestaTexto(404, "No encontrado");
        }

        // Si el proceso renderer de la WebView muere (p. ej. por
        // memoria con el núcleo WASM), en vez de salir al escritorio
        // se recrea la WebView y se vuelve a la página inicial.
        @Override
        public boolean onRenderProcessGone(WebView vista,
                RenderProcessGoneDetail detalle) {
            if (vista == web) {
                web = new WebView(MainActivity.this);
                WebSettings ajustes = web.getSettings();
                ajustes.setJavaScriptEnabled(true);
                ajustes.setDomStorageEnabled(true);
                ajustes.setMediaPlaybackRequiresUserGesture(false);
                ajustes.setAllowFileAccess(false);
                ajustes.setAllowContentAccess(false);
                web.setWebViewClient(new ClienteWeb());
                        web.addJavascriptInterface(new PuenteCompleta(), "AndroidCompleta");
                        web.addJavascriptInterface(new PuenteEstado(), "AndroidEstado");
        web.addJavascriptInterface(new PuenteEstado(), "AndroidEstado");
        setContentView(web);
                web.loadUrl(urlInicio);
            }
            return true;
        }
    }

    // Sirve un fichero de assets/ con su tipo MIME.
    private WebResourceResponse servirAsset(String nombre) {
        try {
            InputStream entrada = getAssets().open(nombre);
            return new WebResourceResponse(tipoMime(nombre), "UTF-8",
                    200, "OK", cabeceras(), entrada);
        } catch (IOException e) {
            return respuestaTexto(404, "No encontrado: " + nombre);
        }
    }

    // Puente a csdb.dk: solo ese dominio, https, ritmo >=3 s y con
    // nuestro User-Agent. Devuelve el cuerpo tal cual (HTML, XML o
    // binario de la descarga) y el código HTTP real (429 incluido,
    // para que la página avise como en escritorio).
    private WebResourceResponse puenteCsdb(Uri uri) {
        String destino = uri.getQueryParameter("u");
        if (destino != null) {
            try {
                destino = URLDecoder.decode(destino, "UTF-8");
            } catch (Exception ignorado) {
                // getQueryParameter ya decodifica; si falla, tal cual.
            }
        }
        Respuesta r = descargarCsdb(destino);
        return new WebResourceResponse(r.tipo, "UTF-8", r.codigo,
                r.codigo == 200 ? "OK" : "CSDb " + r.codigo,
                cabeceras(), new ByteArrayInputStream(r.cuerpo));
    }

    // ---------- Mini-servidor HTTP local (127.0.0.1) ----------
    // Sirve los assets y el puente /proxy con cabeceras COOP/COEP
    // para que la página quede cross-origin isolated y el núcleo
    // WASM con hilos pueda usar SharedArrayBuffer. Solo escucha en
    // 127.0.0.1: nada queda expuesto a la red local.
    private void arrancarServidorLocal() {
        try {
            // Puerto fijo (0.33): con puerto aleatorio el origen
            // 127.0.0.1:puerto cambiaba en cada arranque y se
            // perdían localStorage/IndexedDB (estados preguardados).
            // Si está ocupado, se cae a uno aleatorio.
            ServerSocket servidor;
            try {
                servidor = new ServerSocket(48123, 50,
                        InetAddress.getByName("127.0.0.1"));
            } catch (IOException ocupado) {
                servidor = new ServerSocket(0, 50,
                        InetAddress.getByName("127.0.0.1"));
            }
            final ServerSocket servidorFinal = servidor;
            urlInicio = "http://127.0.0.1:" + servidor.getLocalPort()
                    + "/assets/index.html";
            Thread hilo = new Thread(() -> {
                while (!servidorFinal.isClosed()) {
                    try {
                        final Socket cliente = servidorFinal.accept();
                        new Thread(() -> atender(cliente)).start();
                    } catch (IOException e) {
                        return; // servidor cerrado: se acabó
                    }
                }
            });
            hilo.setDaemon(true);
            hilo.start();
        } catch (IOException e) {
            // Sin servidor local se sigue por interceptación de
            // assets (sin hilos, más lento, pero funciona).
        }
    }

    // Atiende una petición HTTP sencilla (solo GET, sin keep-alive).
    private void atender(Socket cliente) {
        try {
            BufferedReader lector = new BufferedReader(
                    new InputStreamReader(cliente.getInputStream(),
                            StandardCharsets.UTF_8));
            String linea = lector.readLine();
            if (linea == null) { cliente.close(); return; }
            String[] partes = linea.split(" ");
            String ruta = partes.length > 1 ? partes[1] : "/";
            // Se consumen las cabeceras (no se necesitan).
            String cab;
            while ((cab = lector.readLine()) != null
                    && !cab.isEmpty()) { /* descartar */ }
            OutputStream salida = cliente.getOutputStream();
            if (ruta.startsWith("/proxy?")) {
                String destino = null;
                for (String par : ruta.substring(7).split("&")) {
                    if (par.startsWith("u=")) {
                        destino = URLDecoder.decode(
                                par.substring(2), "UTF-8");
                    }
                }
                Respuesta r = descargarCsdb(destino);
                escribirRespuesta(salida, r.codigo, r.tipo, r.cuerpo);
            } else if (ruta.startsWith("/assets/")) {
                String nombre = URLDecoder.decode(
                        ruta.substring("/assets/".length()), "UTF-8");
                int q = nombre.indexOf('?');
                if (q >= 0) nombre = nombre.substring(0, q);
                try (InputStream entrada = getAssets().open(nombre)) {
                    escribirRespuesta(salida, 200, tipoMime(nombre),
                            leerTodo(entrada));
                } catch (IOException e) {
                    escribirRespuesta(salida, 404, "text/plain",
                            ("No encontrado: " + nombre)
                                    .getBytes(StandardCharsets.UTF_8));
                }
            } else {
                escribirRespuesta(salida, 404, "text/plain",
                        "No encontrado".getBytes(StandardCharsets.UTF_8));
            }
            salida.flush();
            cliente.close();
        } catch (IOException e) {
            try { cliente.close(); } catch (IOException ignorado) {}
        }
    }

    // Respuesta HTTP con aislamiento cross-origin. COEP en modo
    // credentialless para que las capturas de csdb.dk (<img> sin
    // CORS) sigan cargando.
    private void escribirRespuesta(OutputStream salida, int codigo,
            String tipo, byte[] cuerpo) throws IOException {
        String cabeceras = "HTTP/1.1 " + codigo + " OK\r\n"
                + "Content-Type: " + tipo + "\r\n"
                + "Content-Length: " + cuerpo.length + "\r\n"
                + "Cross-Origin-Opener-Policy: same-origin\r\n"
                + "Cross-Origin-Embedder-Policy: credentialless\r\n"
                + "Cross-Origin-Resource-Policy: same-origin\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        salida.write(cabeceras.getBytes(StandardCharsets.UTF_8));
        salida.write(cuerpo);
    }

    // Respuesta del puente a CSDb, reutilizable por interceptación
    // y por el servidor local.
    private static class Respuesta {
        int codigo; String tipo; byte[] cuerpo;
        Respuesta(int c, String t, byte[] b) {
            codigo = c; tipo = t; cuerpo = b;
        }
    }

    private Respuesta descargarCsdb(String destino) {
        if (destino == null) {
            return new Respuesta(400, "text/plain",
                    "Falta u".getBytes(StandardCharsets.UTF_8));
        }
        URL url;
        try {
            url = new URL(destino);
        } catch (Exception e) {
            return new Respuesta(400, "text/plain",
                    "URL no válida".getBytes(StandardCharsets.UTF_8));
        }
        if (!"https".equals(url.getProtocol())
                || !"csdb.dk".equals(url.getHost())) {
            return new Respuesta(403, "text/plain",
                    "Solo csdb.dk".getBytes(StandardCharsets.UTF_8));
        }
        synchronized (CERROJO_CSDB) {
            long espera = 3000 - (System.currentTimeMillis()
                    - ultimaPeticionCsdb);
            if (espera > 0) {
                try { Thread.sleep(espera); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            ultimaPeticionCsdb = System.currentTimeMillis();
            HttpURLConnection conexion = null;
            try {
                conexion = (HttpURLConnection) url.openConnection();
                conexion.setRequestProperty("User-Agent", AGENTE);
                conexion.setConnectTimeout(20000);
                conexion.setReadTimeout(60000);
                int codigo = conexion.getResponseCode();
                InputStream entrada = codigo >= 400
                        ? conexion.getErrorStream()
                        : conexion.getInputStream();
                byte[] cuerpo = entrada == null
                        ? new byte[0] : leerTodo(entrada);
                String tipo = conexion.getContentType();
                if (tipo == null) tipo = "application/octet-stream";
                return new Respuesta(codigo,
                        tipo.split(";", 2)[0].trim(), cuerpo);
            } catch (IOException e) {
                return new Respuesta(502, "text/plain",
                        ("Sin conexión con CSDb: " + e.getMessage())
                                .getBytes(StandardCharsets.UTF_8));
            } finally {
                if (conexion != null) conexion.disconnect();
            }
        }
    }

    // Lee un InputStream entero a memoria sin readAllBytes (API 33+).
    private byte[] leerTodo(InputStream entrada) throws IOException {
        ByteArrayOutputStream salida = new ByteArrayOutputStream();
        byte[] trozo = new byte[16384];
        int leidos;
        while ((leidos = entrada.read(trozo)) != -1) {
            salida.write(trozo, 0, leidos);
        }
        return salida.toByteArray();
    }

    // Cabeceras para los assets: sin caché rara y con aislamiento de
    // origen cruzado, que es lo que pide el núcleo WASM con hilos de
    // EmulatorJS si la WebView lo soporta; si no, usa la variante sin
    // hilos y no pasa nada.
    private Map<String, String> cabeceras() {
        Map<String, String> mapa = new HashMap<>();
        mapa.put("Cross-Origin-Opener-Policy", "same-origin");
        mapa.put("Cross-Origin-Embedder-Policy", "credentialless");
        mapa.put("Access-Control-Allow-Origin", "*");
        return mapa;
    }

    private WebResourceResponse respuestaTexto(int codigo, String texto) {
        return new WebResourceResponse("text/plain", "UTF-8", codigo,
                "Error", Collections.emptyMap(),
                new ByteArrayInputStream(
                        texto.getBytes(StandardCharsets.UTF_8)));
    }

    private String tipoMime(String nombre) {
        String n = nombre.toLowerCase();
        if (n.endsWith(".html")) return "text/html";
        if (n.endsWith(".js")) return "text/javascript";
        if (n.endsWith(".css")) return "text/css";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".wasm")) return "application/wasm";
        return "application/octet-stream";
    }
}
