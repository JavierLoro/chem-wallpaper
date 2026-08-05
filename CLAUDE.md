# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with
code in this repository.

> El código, los comentarios y este documento están en español; mantén ese
> idioma al añadir código o documentación.

**Química Wallpaper** — fondo de pantalla animado (live wallpaper) para Android. Al tocar la pantalla se
generan átomos que flotan y rebotan; cuando dos partículas compatibles chocan,
reaccionan y forman compuestos según una tabla química. Mantener pulsada una
partícula permite arrastrarla y lanzarla para forzar reacciones. Agitar el
móvil desvanece todas las partículas.

## Arquitectura

Dos capas con responsabilidades estrictas:

- **C++ (`app/src/main/cpp/engine.cpp`)** — TODA la simulación: física
  (integración, rebotes elásticos por masa, deriva browniana, fricción),
  tabla de reacciones, descomposición de inestables, arrastre con muelle,
  shake. No sabe nada de Android salvo JNI. ~350 líneas, un solo fichero
  a propósito.
- **Kotlin (`app/src/main/java/dev/jlc/chemwallpaper/`)** — todo lo demás:
  - `ChemWallpaperService.kt`: `WallpaperService` + `Engine`. Ciclo de vida de
    la surface, hilo de render con Canvas, entrada táctil, acelerómetro,
    lectura de preferencias, y los DOS estilos de dibujo (esferas / enlaces).
    Contiene también `NativeEngine` (puente JNI), `Prefs` y `Chem` (datos de
    especies y estructuras moleculares).
  - `SettingsActivity.kt`: pantalla de ajustes (launcher + engranaje de la
    preview del sistema) con botón "Establecer como fondo".

El renderizado es Canvas (no OpenGL) por decisión deliberada: con ≤150
partículas el hardware canvas sobra, y da texto/gradientes gratis. Si algún
día se quiere GLES, solo se sustituye `drawFrame` — el motor no cambia.

## Invariantes críticos (romperlos = crash o bugs silenciosos)

1. **Orden de especies sincronizado a mano, en TRES sitios.**
   - `enum Species` (+ `MASS`, `UNSTABLE_AFTER`) en engine.cpp.
   - `Chem.LABELS` / `Chem.COLORS` / `Chem.STRUCTURES` en Kotlin (mismos
     índices, y `STRUCTURES` debe tener una entrada — o `null` — por especie).
   - Las constantes privadas `H/O/C/N/NA/CL` de `Chem`
     (ChemWallpaperService.kt), que dan color a los sub-átomos del modo
     enlaces vía `Chem.COLORS[atom.species]`. Reordenar el enum sin tocarlas
     no peta: pinta los átomos con colores equivocados.
   Orden actual (0..18): H, O, C, N, Na, Cl, H2, O2, N2, CO, CH2, NH2,
   H2O, H2O2, CO2, NaCl, CH4, NH3, HCl.

2. **Contrato de hilos.** El C++ NO tiene mutex. Todas las llamadas JNI se
   hacen bajo `synchronized(Prefs.engineLock)` en Kotlin (el táctil llega en
   el hilo UI, la simulación corre en el hilo "ChemRender"). Cualquier
   llamada nativa nueva debe seguir esta regla.

3. **Strides de los buffers planos JNI.** El estado cruza JNI como FloatArray:
   - Partículas, stride **8**: `[x, y, r, species, born01, fade01, dragged, age]`
     (constante `P_STRIDE` en Kotlin y hardcodeado en `getParticles`).
   - Efectos, stride **5**: `[type, x, y, progress01, species]` (`FX_STRIDE`).
   - Cinemática, stride **5**: `[kind, x, y, focus01, holeR_px]` (`CINE_STRIDE`);
     `getCine` devuelve `kind` (0 = ninguna) para no mirar el buffer si no toca.
   Si cambias un stride, cambia AMBOS lados y las constantes.
   Lo que NO cruza JNI y por tanto no entra aquí: `Particle::grace`,
   `Particle::id`, `Particle::held` y el struct `Cine` entero.

4. **Nombres JNI por convención.** Las funciones exportan como
   `Java_dev_jlc_chemwallpaper_NativeEngine_<nombre>` (macro `FN`).
   `NativeEngine` está protegido en proguard-rules.pro — no renombrar el
   paquete/clase sin actualizar ambos.

5. **Capacidades duplicadas que fallan en silencio.** `MAX_PARTICLES = 150`
   existe en engine.cpp y en `ChemWallpaperService` (dimensiona `particleBuf`).
   `getParticles`/`getEffects` recortan con `min(size, capacidad del array)`,
   así que un desajuste no revienta: simplemente deja de dibujar partículas.
   `MAX_EFFECTS = 64` es solo de Kotlin (el vector `fx` del motor no tiene
   tope) — si algún día se generan más de 64 efectos simultáneos, los
   sobrantes no se pintan.

6. **Purga con swap-remove.** El motor elimina partículas muertas con
   swap-remove y recoloca `dragIdx` manualmente. Si tocas la purga, cuida
   ese bookkeeping.

## La química

Tabla en `REACTIONS` (engine.cpp), clave = par ordenado `min*100+max`.
Cadenas: H→H₂→H₂O / H₂O₂ (inestable, se descompone a los 3.5s en H₂O+O),
C→CO→CO₂, Na+Cl→NaCl, N→NH₂→NH₃, C→CH₂→CH₄. Easter egg: CH₄+O₂ → combustión
(efecto `FX_BOOM` con onda expansiva que empuja vecinos + H₂O extra).

- Colores CPK estándar por elemento; radio ∝ ∛masa.
- Prob. de reacción al chocar: 85% (`REACT_PROB`); el resto rebota elástico.
- Arrastrar garantiza reacción si `dragAlwaysReacts` (preferencia de usuario,
  se inyecta por JNI `setDragAlwaysReacts`).
- Compuestos terminales (H₂O, CO₂, NaCl, NH₃, HCl, N₂...) no aparecen en la
  tabla como reactivos, salvo CH₄ (combustión) — "terminal" es implícito.

## Estilos de renderizado

Preferencia `molecule_style` ("circles" | "bonds"):

- **circles**: cada partícula es un círculo con halo, brillo y su fórmula.
- **bonds**: los compuestos se dibujan con estructura molecular real —
  `Chem.STRUCTURES` define átomos (offsets relativos al radio, sub-radio) y
  enlaces (pares de índices + orden: simple/doble/triple → 1/2/3 líneas
  paralelas). Rotan lentamente (ángulo = `age * 0.5 + species * 1.3`).
  NaCl no lleva línea de enlace (iónico). Los átomos base son esferas
  siempre. Añadir una molécula nueva al modo enlaces = una entrada más en
  `STRUCTURES`.

Las preferencias se leen en vivo: el servicio es
`OnSharedPreferenceChangeListener`, así que cambiar ajustes con la preview
abierta se refleja al instante.

## Fondo de imagen

Preferencia `bg_image_uri` (null = color sólido `Chem.BG_COLOR`):

- La Activity elige la foto con SAF (`ACTION_OPEN_DOCUMENT`) y hace
  `takePersistableUriPermission`; al reemplazarla o quitarla suelta el permiso
  anterior (se acumulan y hay tope por app). **No hay permisos de
  almacenamiento en el manifiesto y no deben añadirse**: SAF es justo lo que
  los evita.
- El servicio decodifica en el hilo "ChemBgLoad" (no en el principal) con
  `inSampleSize` contra `max(ancho, alto)` de la surface y `RGB_565`, aplica la
  rotación EXIF una sola vez (`BitmapFactory` la ignora → fotos tumbadas) y
  publica el bitmap con `@Volatile`.
- **El bitmap NO es estado del motor**: no va bajo `Prefs.engineLock` (el
  invariante nº2 cubre solo las llamadas JNI); se publica del hilo de carga al
  de render con `@Volatile`.
- **Nunca se llama a `recycle()`**: `stopRendering()` hace `join(500)` —con
  timeout—, así que no se puede demostrar que el hilo de render haya soltado el
  bitmap. Se pone la referencia a null y lo libera el GC.
- Se dibuja en center-crop + velo `Chem.BG_SCRIM` (~47% de negro); sin velo las
  fórmulas y los efectos (tonos claros) desaparecen sobre fotos claras. Ese es
  el mando si el fondo se ve demasiado oscuro o demasiado claro.
- Cualquier fallo al leer la URI (permiso revocado, foto borrada, formato
  ilegible) cae en silencio al color sólido; la preferencia se conserva.

## Limpieza automática de la pantalla

Dos mecanismos, ambos reusan `fading` (el mismo desvanecido del shake):

1. **Timer de terminales** (`TERMINAL_TTL = 25 s`): lo que ya no puede
   reaccionar se desvanece solo.
2. **Tope por especie** (`MAX_PER_SPECIES = 10`, revisado cada
   `CULL_INTERVAL = 2 s` en `cullOverflow()`): si se acumulan más de 10 de una
   especie, se van los de mayor `idle`. **Los átomos base están exentos**: son
   la materia prima del toque y limitarlos castigaría la interacción principal.

- **La terminalidad es DERIVADA, no una lista**: `SpeciesFlags` marca como
  reactivo todo lo que aparece en `REACTIONS` y terminal es "lo que no". Sale
  `N2, H2O, H2O2, CO2, NaCl, NH3, HCl` (verificado ejecutando el motor).
  **Efecto lateral a tener presente**: si algún día añades una reacción que
  consuma H₂O, el H₂O dejará de desvanecerse solo, en silencio.
- `SpeciesFlags` vive en un static local (`flags()`) a propósito: como objeto a
  nivel de namespace dependería del orden de declaración respecto a
  `REACTIONS`, y declarado junto a `MASS` iteraría un mapa vacío — todo saldría
  no-terminal y la feature no haría nada, sin aviso.
- `Particle::idle` (no `age`) manda en la limpieza: se pone a 0 al coger y al
  soltar una partícula, así manosear algo le renueva la vida y soltar un
  compuesto viejo no lo evapora en la cara del usuario. Se usa `idle` en vez de
  reiniciar `age` porque `age` también mueve la rotación molecular y el `ttl`
  de los inestables.
- Efecto colateral bueno: ahora la pantalla se vacía sola, así que `IDLE_FPS`
  (20 fps) por fin se alcanza; antes no pasaba nunca.

## Cinemáticas (combustión y descomposición)

Las dos reacciones espectaculares NO ocurren en el instante del choque: las
dirige un "director" (`struct Cine`) dentro del motor.

- Línea de tiempo: **anticipación** `CINE_ANTICIPATION = 0.45 s` (la viñeta se
  cierra sobre el punto, el tiempo simulado baja a `CINE_SLOW_MIN = 0.15`, los
  reactivos tiemblan) → **clímax** (se ejecuta la reacción de verdad) →
  recuperación hasta `CINE_TOTAL = 1.2 s` (el tiempo vuelve a 1 desde
  `CINE_SLOW_CLIMAX = 0.30`).
- `step(dtReal)` separa el tiempo real (avanza el director) del simulado
  (`dtReal * cineTimeScale()`). **El empujón browniano se multiplica también
  por `ts`**: es por frame, no por segundo, y sin escalarlo el slow-mo no se
  nota (la fricción se debilita y la velocidad se dispara para compensar).
- Los reactivos quedan `held`: no se integran, no chocan, no se pueden
  arrastrar, y es el director quien les escribe `x/y` para el temblor (así el
  efecto sale por el buffer de partículas que ya existía, sin canal nuevo).
- Identidad entre frames vía `Particle::id`, no por índice: la purga hace
  swap-remove y los índices se mueven.
- **Solo una cinemática a la vez.** Si llega otra reacción mientras hay una en
  curso, ocurre al instante como siempre — no se pierde ninguna.
- Se cancela en `shake()` (el usuario se lleva los reactivos) y en `init()`
  (una rotación dejaría el foco en coordenadas de la surface vieja).
- La combustión añade `shockwave()`: empuje físico con radio = diagonal de la
  pantalla + efecto `FX_SHOCK` (tipo 4), un anillo que la cruza.

## Parámetros de tuning (engine.cpp, arriba del todo)

- `MAX_PARTICLES = 150` · `REACT_PROB = 0.85`
- `DRAG_K = 0.35` (fricción/flotación) · `FLOAT_JITTER = 14` (deriva)
- `SPRING_K = 18` (muelle del arrastre; al soltar conserva velocidad →
  lanzamiento tipo tirachinas)
- `FADE_TIME = 0.6` (shake) · `BORN_TIME = 0.3`
- Limpieza: `TERMINAL_TTL = 25` · `MAX_PER_SPECIES = 10` · `CULL_INTERVAL = 2`
- Cinemática: `CINE_ANTICIPATION = 0.45` · `CINE_TOTAL = 1.2` ·
  `CINE_SLOW_MIN = 0.15` · `CINE_SLOW_CLIMAX = 0.3` · `CINE_SHAKE = 5` (dp) ·
  `CINE_HOLE_FAR/NEAR = 320/110` (dp) · `BOOM_PUSH = 300` (dp/s)
- `SPAWN_GRACE = 0.5` · `SPAWN_RING = 40` — las partículas de un toque nacen
  repartidas en un anillo y con inmunidad temporal (`Particle::grace`), para
  que se vean los átomos sueltos antes de que aparezcan los compuestos.
  `grace` es interno del motor: NO cruza JNI, así que el invariante nº3
  (strides) no cambia. Si tocas `SPAWN_RING`, mantén la cuerda entre vecinas
  (peor caso n=5 + jitter) por encima de la mayor suma de radios (~31 dp).
- Kotlin: `SHAKE_THRESHOLD = 25 m/s²`, `SHAKE_COOLDOWN_MS = 1500`,
  `IDLE_FPS = 20` (pantalla sin partículas), `ACTIVE_FPS = 60`. El `dt` del
  bucle se limita a `1/20 s` para que tras un parón la simulación no
  atraviese colisiones.

Las magnitudes físicas del motor están en "dp lógicos" convertidos con
`px()` usando la density real — el comportamiento es consistente entre
pantallas.

## Build

- Android Studio: abrir la carpeta y sincronizar (instala NDK/CMake solo).
- CLI (PowerShell, Windows): `.\gradlew.bat assembleDebug` · desde bash:
  `./gradlew assembleDebug`. El SDK sale de `local.properties`
  (`sdk.dir`, no versionado); no hace falta ANDROID_HOME si ese fichero está.
- Otras tareas útiles: `assembleRelease` (minify + proguard), `installDebug`,
  `clean`, y el `lint` estándar de AGP — el proyecto no añade configuración
  propia de lint.
- **No hay tests** (ni `test/` ni `androidTest/`, ni dependencias de test):
  si te piden "ejecutar los tests", no los busques — hay que crearlos.
- Gradle wrapper 9.3.1, AGP 9.1.0, Java 17 (source/target).
- `app/build.gradle.kts` declara **solo** `com.android.application`: no hay
  plugin de Kotlin explícito y aun así los `.kt` compilan (Kotlin integrado en
  AGP 9). No añadas `org.jetbrains.kotlin.android` "para arreglarlo".
  Los fuentes Kotlin viven en `app/src/main/java/`.
- Sin dependencias externas: ni AppCompat ni Material. Activity plana con
  `Theme.Material.NoActionBar`.
- minSdk 26, target/compile 35, ABIs: arm64-v8a + x86_64 (sin `ndkVersion`
  fijada: manda la que traiga AGP). CMake 3.22.1, `-std=c++17`,
  `-O2 -fno-exceptions -fno-rtti` (ojo: nada de `throw` en engine.cpp).
- Chequeo rápido de sintaxis del C++ sin Android (con stub de jni.h):
  `g++ -std=c++17 -fsyntax-only -I<stub> app/src/main/cpp/engine.cpp`

## CI y publicación de releases

Dos workflows en `.github/workflows/`:

- **`ci.yml`** — push a main y PRs: `assembleDebug` + `lintDebug`. Instala
  explícitamente `cmake;3.22.1` con `sdkmanager`: el runner trae SDK y NDK pero
  no siempre esa versión, y AGP falla al configurar el build nativo sin ella.
- **`release.yml`** — se dispara con un tag `v*` (o a mano con
  `workflow_dispatch` sobre un tag existente): compila `assembleRelease`, crea
  la release con `gh release create --generate-notes --verify-tag` y le adjunta
  el APK. El mapping de ProGuard se sube como artifact del run, no a la release.

**La versión sale del tag, no del código.** `app/build.gradle.kts` lee
`-PversionName` / `-PversionCode` con las de siempre (`1.0` / `1`) como
respaldo; el workflow los deriva del tag: `versionName` = tag sin la `v`,
`versionCode` = `major*10000 + minor*100 + patch`. No edites `versionCode` a
mano — un tag y un build local a la vez darían números incoherentes.

**Firma: por defecto, la clave de debug.** `keystore/debug.jks` está versionado
a propósito, con las credenciales estándar de Android
(`android` / `androiddebugkey` / `android`), que no son secretas. El
`.gitignore` excluye `*.jks` y `*.keystore` y luego lo re-incluye con
`!keystore/debug.jks`: si añades ese fichero al repo, comprueba que la
excepción sigue ahí.

Está versionado porque el keystore de debug que genera AGP sola vive en
`~/.android` y **sería distinto en cada runner de CI**: cada release saldría con
una firma nueva y Android rechazaría instalarla encima de la anterior. Es
además la misma clave de debug de la máquina de desarrollo, así que los APKs de
las releases se instalan sobre los builds locales sin desinstalar.

Consecuencias de firmar con debug, si algún día importan: no vale para Play
Store, y cualquiera puede firmar un APK con esa clave (es pública) — no
distingue una build oficial de una de un tercero.

Para pasar a una firma de verdad no hay que tocar código: basta con definir
`KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` y `KEY_PASSWORD`. Si están,
`signingConfigs` crea la config `release` y esta gana; si no, se cae a `debug`.
En CI el keystore viaja como secreto `KEYSTORE_BASE64` y se decodifica a un
fichero temporal del runner. Ojo: cambiar de clave rompe las actualizaciones de
quien ya tenga instalada una versión firmada con debug.

El paso de renombrar busca el `.apk` con `find` en vez de asumir el nombre: AGP
lo llama `app-release.apk` o `app-release-unsigned.apk` según haya firma o no.

`GITHUB_TOKEN` es automático, pero el job necesita `permissions: contents:
write` para crear la release.

## Ciclo de vida (fuente nº1 de bugs en wallpapers)

La surface se crea/destruye constantemente (bloqueo de pantalla, preview,
cambio de launcher). El flujo implementado:
`onSurfaceChanged` → `NativeEngine.init` (idempotente, conserva partículas y
las recoloca si cambia el tamaño) → `applyPrefs` → render si visible.
`onVisibilityChanged(false)` y `onSurfaceDestroyed` paran el hilo de render y
des-registran el acelerómetro (batería). `onDestroy` libera el motor nativo.

## Ideas pendientes (discutidas, no implementadas)

- Gravedad por inclinación (acelerómetro → vector gravedad en el motor;
  las pesadas caen más rápido).
- Shake gradual: agitar suave = acelerar partículas (más reacciones),
  fuerte = borrar.
- Códice de compuestos descubiertos (persistencia + celebración la primera
  vez que se forma cada uno).
- Catalizadores (Pt/Fe), zonas de temperatura, azufre/lluvia ácida,
  electrólisis manteniendo pulsado, tabla de reacciones en fichero de datos,
  paletas por hora del día, thumbnail propio del selector
  (ahora usa un icono genérico del sistema).

## Historia

Nació como demo HTML/JS (mismo comportamiento, misma tabla) y se portó a
C++/Kotlin. Originalmente se planteó en Rust; se cambió a C++ por integración
nativa con NDK/CMake sin toolchain extra.
