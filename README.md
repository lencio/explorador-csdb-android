# Explorador CSDb para Android

App Android para navegar las demos de Commodore 64 de
[csdb.dk](https://csdb.dk) por mes desde 1982, ver su ficha con
captura y créditos, descargarlas y lanzarlas en un emulador C64
embebido sin salir de la app. Modo claro/oscuro/sistema, teclado
C64 en pantalla, pantalla completa apaisada, demos multidisco con
selector de discos y LED verde de actividad de la 1541.

**LencioAsimov**, con la ayuda de **Muse** (asistente personal de
Meta). Versión del fuente: **0.63**.

La versión de escritorio (Windows/macOS/Linux, lanza en VICE o en
MiSTer) está en
[lencio/explorador-csdb](https://github.com/lencio/explorador-csdb).

## Cómo funciona

App nativa mínima en Java, sin Gradle ni frameworks. Una WebView
carga la página del explorador desde los assets y un puente nativo
hace las peticiones a csdb.dk (solo ese dominio, por HTTPS, con
≥3 s entre peticiones y User-Agent propio), así no hay problema de
CORS ni hace falta mini-servidor. El mes/año, tipo y búsqueda se
conservan entre sesiones.

El emulador es el núcleo `vice_x64` de libretro/VICE compilado
nativo (arm64-v8a y armeabi-v7a) con un frontend JNI propio
(`nativo/frontend.c`, comentado en español): vídeo RGB565 a
SurfaceView escalada por SurfaceFlinger, audio AudioTrack a
44100 Hz con ReSID, reloj de presentación PAL a 50,125 Hz con
corrección de deriva, warp de carga (una demo multidisco con
1541 real suena en unos 4 segundos en un móvil modesto), cambio
de disco en caliente y LED de actividad de disco siguiendo la
interfaz LED de libretro. El botón principal lanza en disco
completo con 1541 real si la demo trae disco(s), generando la
lista `.m3u` sola; la vía rápida solo queda para demos sin disco.
La app es solo catálogo CSDb: no abre archivos locales. Además
del catálogo por mes, el buscador busca por nombre de demo y de
grupo en todo CSDb.

Permisos: **solo INTERNET**. Sin cuentas, sin rastreo, sin
anuncios. Android 8.0 (API 26) o superior.

## Compilar

El núcleo de libretro/VICE **no está en este repo** (ver
«Licencias»): primero se descarga de su origen oficial.

```bash
./descargar-nucleo.sh   # vice_x64 arm64 + armeabi-v7a del buildbot de libretro
export JAVA_HOME=/ruta/al/jdk-17-o-superior
export ANDROID_HOME=/ruta/al/sdk-de-android
export ANDROID_NDK_HOME=/ruta/al/ndk
./build.sh
```

Sin Gradle: aapt2 + javac + d8 + clang del NDK + zipalign +
apksigner. Necesita build-tools 35.0.1 y plataforma android-35.
La primera compilación crea una clave de firma propia
(`explorador-release.jks` + `clave-firma.txt`, permisos 600):
**hay que conservarla** fuera de cualquier repo, porque las
actualizaciones deben firmarse con la misma clave o Android no
las instalará encima.

## Instalar

Copia el `explorador-csdb.apk` resultante al móvil y ábrelo.
Android pedirá permitir la instalación desde esa fuente la
primera vez; es normal en apps fuera de Play Store.

## Licencias y por qué no hay APK publicado

El código de esta app es de LencioAsimov, con la ayuda de Muse.
El emulador es [VICE](https://vice-emu.sourceforge.io/) en su
versión de núcleo de [libretro](https://www.libretro.com/)
(`vice_x64`, GPLv2), obra de sus autores originales, a quienes
corresponde el crédito del emulador. Ese núcleo incluye las ROMs
del C64 (KERNAL/BASIC/CHARGEN), propiedad de Commodore y no
libres.

Por eso aquí se publica **solo el fuente**: redistribuir el APK
sería redistribuir binarios GPL sin su fuente y las ROMs de
Commodore. Cada cual descarga el núcleo de su origen oficial con
`descargar-nucleo.sh` y compila su APK para uso personal
(sideload), igual que VICE de escritorio distribuye sus ROMs
desde hace décadas.

El icono usa el logo de CSDb, de csdb.dk.

## Limitaciones honestas

- Probado en un móvil modesto con Android 11 (32 bits): carga
  multidisco en unos 4 s, 50 fps sostenidos sin intervalos de
  frame largos, audio sin huecos en régimen, teclado verificado
  tecleando en BASIC. En otros aparatos no está probado.
- `.rar/.7z/.bz2/.xz` no se descomprimen.
- La búsqueda global muestra hasta 100 resultados por vía
  (nombre de demo y nombre de grupo); si CSDb encuentra más,
  hay que afinar el texto.
- iOS no cubierto.

## Estructura

- `src/es/lencioasimov/exploradorcsdb/` — `MainActivity.java`
  (catálogo, puente a csdb.dk, estado persistente) y
  `EmuActivity.java` (pantalla del emulador, teclado, discos,
  LED, pantalla completa).
- `assets/index.html` — la página del explorador.
- `nativo/frontend.c` — frontend JNI del núcleo libretro.
- `descargar-nucleo.sh` — descarga el núcleo de su origen oficial.
- `build.sh` — compila y firma el APK.
- `AndroidManifest.xml`, `res/` — manifiesto, tema e icono.

## Créditos

- **LencioAsimov** — la app.
- **Muse** (asistente personal de Meta) — ayuda en el desarrollo.
- Autores de **VICE** y del núcleo `vice_x64` de **libretro** —
  el emulador.
- **csdb.dk** y su comunidad — el catálogo de demos.


## Android TV (0.55-0.56)

El mismo APK funciona en móvil y Android TV: categoría Leanback y
banner para el launcher de TV, navegación completa con mando
(cruceta, OK y atrás) en lista, ficha y buscador, teclado C64 en
pantalla manejable con cruceta, botones de disco y LED de actividad
visibles, y demo a pantalla completa apaisada al lanzar. Sin mando
en pantalla: la cruceta actúa como joystick puerto 2 y OK como
fuego; con el teclado abierto, la cruceta navega las teclas.

0.56: la primera demo al cargar mes muestra su imagen en la
ficha sin mover el foco, y la captura se prueba en PNG, GIF y
JPG (CSDb no siempre la tiene en PNG; «Bad Apple 64» la tiene
en GIF). Verificado en Android TV con junio de 2014.


0.57: en Android TV los controles van en vertical en la franja
negra izquierda y los botones de disco con el LED en la franja
negra derecha, demo 4:3 centrada sin que nada la tape; al abrir
el teclado/mando la demo se encoge al hueco libre. Cruceta entre
franjas con foco visible.


0.58: en Android TV se retira el botón de pantalla completa de
la franja izquierda (la demo ya nace a pantalla completa y no
hacía nada); quedan teclado, joystick y cerrar. En el móvil el
botón se queda. Verificado en Android TV con Vicious Sid y Edge
of Disgrace, foco cruceta entre franjas sin huecos.

0.59: panel joystick pulsable con el mando de TV. Antes, con el
panel abierto, la cruceta iba directa al joystick puerto 2 y los
botones del panel solo respondían al dedo, así que ningún botón
se podía pulsar con OK (a diferencia del teclado). Ahora la
cruceta recorre ◀ ▲ ▼ ▶ FUEGO, OK pulsa cada botón en el núcleo
y atrás cierra devolviendo el foco. Botones de disco unificados
en TV: icono encima, nombre debajo, mismo tamaño y alineación,
LED a la izquierda de Disco 1. Verificado en Android TV con
Vicious Sid (2 discos) y Edge of Disgrace (3 discos).

0.60: fuera la opción de elegir/abrir archivos locales y el
año-mes de ejemplo (botón con demos incrustadas y mes inicial
fijo). La app queda centrada en el catálogo CSDb: por defecto
el mes actual y, con estado guardado, el último mes usado.
Verificado en Android TV cargando un mes y lanzando demos de
2 y 3 discos, con persistencia tras cerrar la app.

0.61: búsqueda global por nombre de demo y de grupo en todo
CSDb, no solo en el mes cargado. Campo con botón «Buscar»: dos
peticiones a la búsqueda avanzada de csdb.dk (nombre de release
y nombre de grupo), limitadas a los cuatro tipos demo, con
>=3 s entre peticiones y hasta 100 resultados por vía sin
duplicados. Ficha y lanzamiento igual que desde el mes. En TV
el teclado del sistema solo se abre con OK sobre el campo.
Verificado en Android TV buscando un grupo y una demo, abriendo
la ficha y lanzándola, con persistencia tras cerrar la app.
Verificado también en el móvil tocando: búsqueda por grupo
(49 demos) y por nombre de demo (2 demos), ficha completa y
lanzamiento multidisco, con persistencia tras cerrar la app.

0.62: controles fuera de la demo también en móvil. La barra
(teclado, joystick, pantalla completa, cerrar) salía
semitransparente en medio de la demo en vertical; ahora va
arriba en la franja negra superior y, en apaisado, en vertical
en la franja negra izquierda con los discos y el LED en la
derecha, mismo criterio que en TV. Botones de disco unificados
también en móvil: mismo tamaño y alineación, icono encima y
nombre debajo sin partir, LED a la izquierda de Disco 1.
Verificado en el móvil con demos de 2 y 3 discos en vertical
y apaisado, y al volver a vertical.

0.63: insets en móvil sin pantalla completa. Con targetSdk 35,
Android 15+ dibuja de borde a borde y la barra de controles
quedaba bajo la barra de estado y los discos bajo la de
navegación en algunos teléfonos; la raíz aplica ahora los
insets de barras y recorte de cámara y todo queda en la zona
segura. Botones de disco con ancho acotado y grupo centrado:
un solo disco ya no ocupa todo el ancho.
