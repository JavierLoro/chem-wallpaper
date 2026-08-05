# Química Wallpaper

[![CI](https://github.com/JavierLoro/chem-wallpaper/actions/workflows/ci.yml/badge.svg)](https://github.com/JavierLoro/chem-wallpaper/actions/workflows/ci.yml)

Fondo de pantalla animado para Android donde la química pasa de verdad: tocas
la pantalla, aparecen átomos, y cuando chocan reaccionan y forman compuestos
siguiendo una tabla de reacciones real.

No es una animación pregrabada. Hay un motor de simulación en C++ por debajo
—física, masas, choques elásticos, descomposición de inestables— y Kotlin solo
se encarga de dibujarlo.

## Qué se puede hacer

- **Tocar** — genera de 3 a 5 átomos base (H, O, C, N, Na, Cl), repartidos en
  un anillo para que se vean sueltos antes de empezar a combinarse.
- **Arrastrar** — coges una partícula con el dedo y la lanzas contra otra para
  forzar la reacción. Al soltar conserva la velocidad del gesto, tipo
  tirachinas.
- **Agitar el móvil** — desvanece todo y deja la pantalla limpia.

Las partículas flotan con deriva browniana, rebotan entre sí según su masa y
chocan contra los bordes. Al colisionar dos compatibles reaccionan el 85 % de
las veces; el resto rebota.

## La química

```
H  + H   → H₂        C   + O   → CO       Na + Cl  → NaCl
O  + O   → O₂        CO  + O   → CO₂      H  + Cl  → HCl
N  + N   → N₂        C   + O₂  → CO₂
H₂ + O   → H₂O       H₂  + N   → NH₂      C   + H₂  → CH₂
H₂ + O₂  → H₂O₂      H   + NH₂ → NH₃      CH₂ + H₂  → CH₄
```

- El **H₂O₂ es inestable**: a los 3,5 segundos se descompone en H₂O + O.
- **CH₄ + O₂ → combustión.** Es el easter egg: la cadena hasta el metano es
  larga, y cuando lo juntas con oxígeno hay explosión.
- Colores CPK estándar por elemento y radio proporcional a la raíz cúbica de la
  masa, así que un átomo de cloro se ve claramente más gordo que uno de
  hidrógeno.

## Cinemáticas

Las dos reacciones espectaculares no ocurren de golpe: se toman su tiempo.

- **Combustión** — los reactivos quedan suspendidos y tiemblan, una viñeta
  oscurece todo salvo el punto de la reacción, la simulación entera entra en
  cámara lenta… y entonces detona, con una onda expansiva que cruza la pantalla
  y empuja a todas las demás partículas.
- **Descomposición del H₂O₂** — el mismo tratamiento en pequeño: foco, cámara
  lenta, la molécula tiembla y se rompe.

## Limpieza automática

Para que la pantalla no acabe siendo una sopa de H₂O y CO₂:

- Los compuestos que **ya no pueden reaccionar** se desvanecen solos a los 25
  segundos. Qué compuestos son esos no está escrito a mano: se deduce de la
  propia tabla de reacciones.
- Si se **acumulan más de 10 de una misma especie**, los más viejos se van. Los
  átomos base están exentos: son la materia prima y limitarlos castigaría el
  tocar la pantalla.

## Ajustes

- **Estilo de moléculas**
  - *Esferas* — cada molécula es un círculo con su fórmula.
  - *Enlaces* — los compuestos se dibujan con su estructura real: el H₂O como
    la clásica "Mickey", el CO₂ lineal con dobles enlaces, el CH₄ en cruz…
    y rotan lentamente.
- **Arrastrar garantiza la reacción** — con esto activo, lanzar una partícula
  contra otra compatible siempre reacciona en vez del 85 % habitual.
- **Fondo** — puedes usar una foto del dispositivo como fondo. Se recorta para
  llenar la pantalla y se oscurece un poco para que las partículas se lean.

Los ajustes se aplican en vivo: si los cambias con la vista previa del selector
de fondos abierta, se ve al instante.

## Instalar

Descarga el APK de la [última release](https://github.com/JavierLoro/chem-wallpaper/releases/latest),
instálalo (hay que permitir "orígenes desconocidos"), abre la app y pulsa
**Establecer como fondo de pantalla**.

Los APKs van firmados con la clave de depuración, no con una de distribución:
se instalan sin problema, pero no vienen de Play Store ni pretenden hacerlo.

## Compilar

Necesitas el SDK de Android con NDK y CMake. Android Studio los instala solo al
sincronizar el proyecto.

```bash
./gradlew assembleDebug    # APK en app/build/outputs/apk/debug/
./gradlew installDebug     # instalar en un dispositivo conectado
```

En Windows/PowerShell: `.\gradlew.bat assembleDebug`.

La ruta del SDK sale de `local.properties`, que no está versionado. Si no lo
tienes, créalo con `sdk.dir=/ruta/a/tu/Android/sdk` (Android Studio lo genera
al abrir el proyecto).

- Android 8.0 (API 26) o superior
- ABIs: `arm64-v8a` y `x86_64`

### Publicar una versión

Empujar un tag `vX.Y.Z` dispara el workflow de release: compila el APK firmado,
crea la release en GitHub y le adjunta el APK.

```bash
git tag -a v1.1.0 -m "Descripción de la versión"
git push origin v1.1.0
```

El `versionName` y el `versionCode` salen del propio tag, así que no hay que
tocar `build.gradle.kts` para sacar una versión. Se firma con la clave de debug
versionada en `keystore/` salvo que se configuren los secretos de una clave
propia; el porqué está en [`CLAUDE.md`](CLAUDE.md#ci-y-publicación-de-releases).

## Cómo está hecho

Dos capas con responsabilidades estrictas:

- **`app/src/main/cpp/engine.cpp`** — toda la simulación: física, tabla de
  reacciones, descomposición, cinemáticas y limpieza. No sabe nada de Android
  más allá de JNI. Un solo fichero, a propósito.
- **`app/src/main/java/…/ChemWallpaperService.kt`** — el `WallpaperService`:
  ciclo de vida de la surface, hilo de render, entrada táctil, acelerómetro y
  los dos estilos de dibujo.

El estado cruza JNI como arrays planos de `float` una vez por frame, sin crear
objetos por partícula.

El renderizado es **Canvas, no OpenGL**, por decisión deliberada: con un tope
de 150 partículas el canvas por hardware sobra y da texto y degradados gratis.
Corre a 60 fps con actividad y baja a 20 cuando la pantalla se vacía.

**Sin dependencias externas**: ni AndroidX, ni Material, ni bibliotecas de
gráficos. Solo el framework de Android.

Si vas a tocar el código, `CLAUDE.md` documenta la arquitectura en detalle y,
sobre todo, los invariantes que hay que respetar para no romper nada en
silencio.
