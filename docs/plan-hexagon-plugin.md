# Plan: texto en el NPU sin código del Hexagon SDK en LATAS

Objetivo: que ni el repositorio ni la APK pública contengan código compilado con el Hexagon SDK ni dependan de él al compilar, y que
la app **ya compilada** descargue, la primera vez que se pide "Texto en el NPU", el backend Hexagon que publica llama.cpp, en **la versión
exacta que corresponde al llama.cpp que lleva LATAS**.

Estado: **plan, nada implementado.** Hay una puerta de decisión (fase 0) que puede hacer inviable todo lo demás.

## Hechos comprobados

- llama.cpp publica en cada versión `llama-<tag>-bin-android-arm64-snapdragon.tar.gz` (≈ 66 MB). Dentro, en `lib/`:
  `libggml-base.so`, `libggml-cpu.so`, `libggml-hexagon.so` (≈ 9 MB) y `libggml-htp-v73/v75/v79/v81/v85.so` (≈ 1 MB cada uno).
- Ese `libggml-hexagon.so` es un **complemento** (backend cargable): solo depende de `liblog`, `libdl`, `libc`, `libm` y `libggml-base.so`.
  Es decir, necesita que el proceso tenga un `libggml-base.so` compatible; no necesita el resto de ggml.
- El `ggml-hexagon` que lleva LATAS (`app/src/main/cpp/llama.cpp-1.0.0/ggml/src/ggml-hexagon`) es **idéntico** al de la versión `b12345` de
  llama.cpp en los archivos comprobados (`ggml-hexagon.cpp`, `htp-*.h`, `htp/main.c`, `htp/matmul-ops.c`). El comentario de
  `llama_subproject/CMakeLists.txt` dice `b12359`: la herramienta de la fase 1 decide cuál es la correcta. No todas las versiones tienen
  publicado el paquete (`b12341` no lo tiene; `b12342`-`b12345` sí).
- Hoy LATAS compila ggml **estático** dentro de `liblatas_llama.so` y el backend Hexagon necesita el SDK al compilar (cabeceras, `qaic`,
  stub `htp_iface_stub.c` y los `libggml-htp-*.so`).

## Diseño

1. **`libggml-base.so` compartido.** LATAS compila ggml-base como biblioteca compartida con ese nombre exacto (SONAME), y el resto de
   ggml (registro, CPU, OpenCL) y llama siguen estáticos dentro de `liblatas_llama.so`, que enlaza con ella. Cambio pequeño en el
   CMake de ggml-base (`SHARED`, `GGML_BUILD` privado, `GGML_SHARED` público).
2. **Sin SDK al compilar.** `GGML_HEXAGON=OFF`: desaparecen las tareas de Gradle del SDK, `qaic`, el stub y los `.so` del NPU de texto.
3. **Cargador propio del complemento** (en el JNI de LATAS, sin activar `GGML_BACKEND_DL` global): `dlopen` del
   `libggml-hexagon.so` descargado, `dlsym("ggml_backend_init")` y `ggml_backend_register`. Equivale al registro perezoso que ya
   teníamos (`GGML_HEXAGON_LAZY_REGISTER`): el NPU solo se abre al elegirlo. `LATAS_HAS_HEXAGON` pasa de ser una definición de compilación a una
   comprobación en tiempo de ejecución ("el complemento está cargado").
4. **Versión dinámica dentro de un rango compatible.** En vez de fijar una etiqueta, la APK lleva un **rango** de versiones de llama.cpp
   (`COMPAT_MIN`..`COMPAT_MAX`) cuyo ggml (cabeceras, backend Hexagon y kernels) es idéntico al que lleva LATAS, y al descargar busca
   por sí sola la más nueva de ese rango que tenga publicado el paquete Snapdragon (comprobando `releases/download/b<N>/…` de la más
   nueva a la más antigua). Así no depende de que una versión concreta siga existiendo, pero nunca coge una que no se haya comprobado.
   - El rango lo calcula `tools/pin_hexagon_plugin.py` comparando el árbol de ggml de LATAS con cada versión publicada; si ninguna coincide
     exacto, dice cuál se acerca más y qué archivos difieren. Una tarea de Gradle compara una huella de las cabeceras de ggml con la del rango y
     **falla la compilación** si llama.cpp cambió y el rango no se recalculó.
   - Integridad: sin hash fijado en la APK, se comprueba el SHA-256 del paquete contra el que GitHub publica para ese archivo
     (`digest` en la API de releases); protege contra descargas dañadas, no contra una cuenta comprometida (es la contrapartida de no fijar).
     Se puede añadir un hash fijado opcional para los lanzamientos.
5. **Descarga en la app.** Al activar "Texto en el NPU" (o con un botón en la tarjeta de aceleración), si faltan los archivos: aviso
   (de dónde vienen, tamaño ≈ 66 MB, que los publica el proyecto llama.cpp, no LATAS), descarga con progreso, comprobación del SHA-256
   del paquete (reusa `Integrity`), extracción **solo** de `libggml-hexagon.so` y del `libggml-htp-v<arquitectura de este chip>.so`
   (la arquitectura se deduce del SoC, como ya se hace), comprobación del SHA-256 de cada archivo y guardado en una carpeta de la app,
   de solo lectura, con el nombre de la etiqueta. Si algo falla, el texto en NPU queda desactivado con el motivo.
6. **Carga.** `ADSP_LIBRARY_PATH` apunta a esa carpeta (más la de bibliotecas nativas) antes de abrir el NPU; después se carga el
   complemento y sigue la lógica actual (`find_devices("HTP")`, reparto de capas, autoprueba).

## Fases

**Fase 0 — Puerta de decisión (en el teléfono, build actual con un cambio mínimo).** *Implementada*: botón "Prueba de kernels del NPU" en la app (`NpuKernels.kt`); ver "Cómo hacer la prueba" abajo. ¿Puede el NPU cargar un `libggml-htp-*.so`
**desde la carpeta de datos de la app**? Las bibliotecas del NPU que ya usamos están en la carpeta de bibliotecas nativas, no en la de datos,
y el demonio de FastRPC que las lee puede no tener permiso (SELinux). Prueba: una opción de depuración que descarga el `libggml-htp` a la
carpeta de datos y apunta `ADSP_LIBRARY_PATH` solo ahí; si el texto en NPU arranca, se sigue; si no, se prueban otras carpetas
(`codeCacheDir`, `noBackupFilesDir`). **Si ninguna sirve, el plan muere** y la alternativa es publicar sin NPU de texto (que quien lo
quiera lo compile con su SDK). También se prueba aquí que `dlopen` de un `.so` descargado funciona en tu Android.

**Fase 1 — Herramienta de fijado (PC).** `tools/pin_hexagon_plugin.py`: elige la etiqueta, descarga el paquete, calcula los SHA-256,
genera el manifiesto y la huella. Comprobación automática: los símbolos que `libggml-hexagon.so` necesita de `libggml-base.so`
(`nm -D --undefined-only`) existen en el `libggml-base.so` que compila LATAS (`nm -D --defined-only`). Es la mejor prueba de
compatibilidad que se puede hacer sin teléfono.

**Fase 2 — Compilación sin SDK (PC).** ggml-base compartido, `GGML_HEXAGON=OFF`, sin tareas del SDK; la APK sale igual que ahora pero sin
NPU de texto; se comprueba que arranca el chat en CPU y GPU (lo que se pueda sin teléfono: compilación, símbolos, `strings`).
Tarea de Gradle que compara la huella.

**Fase 3 — Cargador y descargador (código + prueba en teléfono).** JNI del cargador; descargador con SHA-256; interruptor, aviso y estados
en la app; textos en inglés y español. Prueba en tu teléfono: descargar, activar, `/bench`, y que el log diga qué versión se cargó.

**Fase 4 — Documentación y avisos.** README, `BUILDING.md`, `NOTICE` y pantalla de licencias dicen que el complemento lo publica llama.cpp
y que la APK no contiene código del SDK; checklist de publicación; qué hacer al actualizar llama.cpp (ejecutar la herramienta de fijado).

## Riesgos y lo que no sabemos

- **Fase 0** (arriba): puede cerrar la vía entera.
- **Compatibilidad binaria.** Las comprobaciones de símbolos no garantizan que las estructuras internas coincidan; la garantía es que el código fuente de
  ggml sea el mismo y que se compile con las mismas definiciones. Si el complemento falla al registrarse, se ve en el log y no rompe el resto de la app.
- **No existe paquete para cualquier versión.** Si LATAS lleva una versión de llama.cpp sin paquete, hay que moverla a la más cercana que lo tenga.
- **Google Play** prohíbe descargar código ejecutable; este plan sirve para GitHub y tiendas alternativas.
- **Licencia.** Los binarios del complemento los compila llama.cpp con el SDK de Qualcomm; que puedan redistribuirlos es asunto de ese proyecto. Esto reduce lo
  que LATAS redistribuye pero **no sustituye** la pregunta a Qualcomm sobre la licencia del SDK.
- **Seguridad.** Se ejecuta código descargado: por eso el SHA-256 fijado en la APK y no seguir "la última versión".

## Qué se necesita de ti

- Probar la fase 0 y la fase 3 en tu teléfono (y mandarme el log `LATAS_LLAMA`).
- Decidir si, si la fase 0 falla, se publica sin texto en NPU.

## Cómo hacer la prueba de la fase 0

1. Instala la APK de prueba (la que lleva el botón "Prueba de kernels del NPU" en la sección Avanzado). Sin usar antes el NPU de imágenes en esa sesión.
2. Pulsa el botón: descarga el paquete de llama.cpp (≈ 66 MB; busca la versión dinámicamente en el rango `b12345`–`b12345`), comprueba el SHA-256 y deja solo
   `libggml-htp-v<tu chip>.so` en la carpeta de datos de la app (`files/hexagon-test/`), de solo lectura. Al terminar dice qué versión usó.
3. **Cierra la app del todo** (el sistema fija la ruta de los kernels al abrir el NPU por primera vez en el proceso), ábrela, activa "Texto en el NPU",
   inicia el servidor y manda `/bench`.
4. Resultado:
   - **Arranca en NPU** (`/bench` dice "NPU parcial" o "NPU", no cae a CPU): la fase 0 pasa; el NPU puede leer los kernels desde la carpeta de datos.
   - **Cae a CPU** o no carga: manda el log (`LATAS_LLAMA` y `LATAS_SVC`, las líneas `ADSP_LIBRARY_PATH=` y `PRUEBA de kernels`). Probamos otras carpetas de la app.
5. Pulsa el botón otra vez para desactivar la prueba y borrar los kernels.

Nota: la APK de prueba **sigue llevando** los kernels compilados con el SDK en su carpeta de bibliotecas; durante la prueba el NPU no mira ahí
(la ruta lo excluye), así que si arranca es que cargó los descargados.
