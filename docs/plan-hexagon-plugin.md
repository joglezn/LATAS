# Plan: texto en el NPU sin código del Hexagon SDK en LATAS

Objetivo: que ni el repositorio ni la APK **pública** contengan código compilado con el Hexagon SDK ni dependan de él al compilar, y conservar el
texto en el NPU con cualquier GGUF. Los archivos del NPU los publica el proyecto llama.cpp (no LATAS) y se usa **la versión que corresponde al
llama.cpp que lleva LATAS, buscada dinámicamente**.

Estado: **la prueba A pasó** (v89, Snapdragon 8 Gen 2: `/bench` con "NPU parcial", 30 de 33 capas, prompt 160 tok/s, generación 11,5 tok/s, con los kernels `libggml-htp-v73.so` descargados a `files/hexagon-test/`). Se sigue el **camino 5**. Hechas y probadas en el teléfono (v92, mismo `/bench`: 160,8 tok/s prompt, 11,6 tok/s generación): fases 1, 2, 3a y 3b, y la comprobación de Gradle (`latasCheckHexagonPlugin`). Fase 4 (README, BUILDING, NOTICE, CHANGELOG) escrita. Pendiente: probar otros chips (V75/V79/V81) y la pregunta a Qualcomm.

## Estrategia: primero la prueba de descarga en la app; si no funciona, compilación con `fetch`

```
Prueba A (paso 1): ¿el NPU carga los kernels descargados a la carpeta de datos de la app?
   ├─ SÍ  → Camino 5: la APK pública (sin SDK) descarga el complemento la primera vez que se usa el NPU de texto.
   └─ NO  → Camino 4: compilación con `fetch` (los archivos se descargan al compilar y van en la APK de quien compila) + NOTICE.
```

Los dos caminos comparten el trabajo de las fases 1 a 3; solo cambia **de dónde salen los archivos** y **quién los descarga** (la app o Gradle).
Las APK públicas de lanzamiento se compilan siempre con `none` (sin texto en NPU) si el camino elegido incluye los archivos dentro de la APK.

## Hechos comprobados

- llama.cpp publica en cada versión `llama-<tag>-bin-android-arm64-snapdragon.tar.gz` (≈ 66 MB). Dentro, en `lib/`: `libggml-base.so`, `libggml-cpu.so`,
  `libggml-hexagon.so` (≈ 9 MB) y `libggml-htp-v73/v75/v79/v81/v85.so` (≈ 1 MB cada uno). No todas las versiones tienen el paquete (`b12341` no; `b12342`–`b12345` sí).
- Ese `libggml-hexagon.so` es un complemento: solo depende de `liblog`, `libdl`, `libc`, `libm` y `libggml-base.so`.
- El `ggml-hexagon` que lleva LATAS (`app/src/main/cpp/llama.cpp-b12611/ggml/src/ggml-hexagon`) es idéntico (153 archivos, byte a byte) al de `b12347`, `b12359` y `b12360` (rango `12347`–`12360`; `b12352` coincide pero no tiene paquete). Un primer cálculo con 12 archivos dio `b12345`: era erróneo.
  El comentario de `llama_subproject/CMakeLists.txt` dice `b12359`: la herramienta de la fase 1 decide.
- Hoy LATAS compila ggml estático dentro de `liblatas_llama.so` y el backend Hexagon necesita el SDK al compilar (cabeceras, `qaic`, stub y los `libggml-htp-*.so`).
- El repositorio y su historial **no contienen** código del SDK (comprobado por rutas de archivo).

## Trabajo común a los dos caminos

**Fase 1 — Herramienta de versión (PC).** `tools/pin_hexagon_plugin.py`: compara el árbol de ggml de LATAS (cabeceras de `ggml/include`, `ggml-backend-impl.h`,
`ggml-impl.h`, `ggml-hexagon/**`) con las versiones publicadas de llama.cpp, comprueba cuáles tienen el paquete Snapdragon y escribe
`app/src/main/assets/hexagon-plugin.json` con el **rango compatible** (`minBuild`..`maxBuild`) y una huella de las cabeceras. No fija una etiqueta: la APK o
Gradle busca en tiempo de uso la más nueva del rango que tenga el paquete. Una tarea de Gradle falla la compilación si la huella cambió y el rango no se recalculó.
Integridad: SHA-256 del paquete contra el `digest` que GitHub publica para ese archivo (protege de descargas dañadas, no de una cuenta comprometida);
hash fijado opcional para los lanzamientos.

**Fase 2 — Compilación sin SDK (PC).** ggml-base como `libggml-base.so` compartido (SONAME exacto; el resto de ggml y llama siguen estáticos),
`GGML_HEXAGON=OFF`, sin tareas del SDK ni `qaic` ni stub. Comprobación automática: los símbolos que `libggml-hexagon.so` necesita de `libggml-base.so`
existen en el que compila LATAS.

**Fase 3a — Cargador del complemento (JNI).** `dlopen` de `libggml-hexagon.so` desde una carpeta (la de datos o la nativa), `dlsym("ggml_backend_init")`,
`ggml_backend_register`; equivale al registro perezoso que ya teníamos. `LATAS_HAS_HEXAGON` pasa a ser una comprobación en tiempo de ejecución.
`ADSP_LIBRARY_PATH` apunta a la carpeta de los kernels.

## Camino 5 (si la prueba A pasa): descarga en la app

- **Fase 3b.** Al activar "Texto en el NPU", si faltan los archivos: aviso (de dónde vienen, ≈ 66 MB, que los publica llama.cpp), descarga con progreso, SHA-256,
  extracción de `libggml-hexagon.so` y del `libggml-htp-v<arquitectura>.so` de este chip, guardado de solo lectura. Si falla, el texto en NPU queda desactivado con el motivo.
- **Fase 4.** Textos en inglés y español, README, `BUILDING.md`, `NOTICE` y pantalla de licencias (el complemento lo publica llama.cpp; la APK no contiene código del SDK), checklist.

## Camino 4 (si la prueba A falla): compilación con `fetch` + NOTICE

- **Opción de compilación** `-Platas.npuText=none|fetch|sdk` (por defecto `none`):
  - `none`: sin texto en NPU (APK pública de lanzamiento).
  - `fetch`: Gradle busca la versión dentro del rango (como en la fase 1), descarga el paquete oficial, comprueba el SHA-256 y empaqueta `libggml-hexagon.so` y los
    `libggml-htp-*.so` en la APK (carpeta de bibliotecas nativas, la vía que sabemos que funciona). Caché en `.latas-cache/`. No hace falta el SDK.
  - `sdk`: el actual, con el SDK propio de quien compila.
- **Aviso obligatorio:** `fetch` solo funciona con `-Platas.acceptNpuNotice=true`; la compilación imprime de dónde vienen los archivos, que no forman parte de LATAS, que sus
  condiciones son las de sus autores y que quien compila es responsable de lo que haga con la APK. Ninguna APK compilada con `fetch` se publica desde el repositorio
  (sin flujos que la suban).
- **NOTICE, `BUILDING.md`, README y pantalla de licencias:** los archivos son de terceros (llama.cpp), no están en el repositorio, no se redistribuyen desde él; no se debe
  redistribuir una APK compilada así sin comprobar sus condiciones; sin garantía.
- La fase 3b (descargador en la app) no se hace; la fase 3a (cargador) sí, leyendo de la carpeta de bibliotecas nativas.

## Cómo hacer la prueba A (fase 0, ya escrita)

1. Instala la APK de prueba (botón "Prueba de kernels del NPU" en la sección Avanzado). Sin usar antes el NPU de imágenes en esa sesión.
2. Pulsa el botón: descarga el paquete de llama.cpp (≈ 66 MB; busca la versión dentro del rango `b12347`–`b12360`), comprueba el SHA-256 y deja solo
   `libggml-htp-v<tu chip>.so` en la carpeta de datos de la app (`files/hexagon-test/`), de solo lectura. Al terminar dice qué versión usó.
3. **Cierra la app del todo**, ábrela, activa "Texto en el NPU", inicia el servidor y manda `/bench`.
4. Resultado:
   - **Arranca en NPU** ("NPU parcial" o "NPU"): la prueba pasa; camino 5.
   - **Cae a CPU** o no carga: manda el log (`LATAS_LLAMA` y `LATAS_SVC`, líneas `ADSP_LIBRARY_PATH=` y `PRUEBA de kernels`). Probamos otras carpetas de la app
     (`codeCacheDir`, `noBackupFilesDir`); si ninguna sirve, camino 4.
5. Pulsa el botón otra vez para desactivar la prueba y borrar los kernels.

La APK de prueba sigue llevando los kernels compilados con el SDK en su carpeta nativa; durante la prueba el NPU no mira ahí (la ruta lo excluye).

## Riesgos y lo que no sabemos

- **Prueba A:** si el sistema no deja al NPU leer de la carpeta de datos, el camino 5 no existe (el 4 sí).
- **Compatibilidad binaria.** Las comprobaciones de símbolos no garantizan que las estructuras internas coincidan; la garantía es que el código fuente de ggml sea el mismo y
  se compile con las mismas definiciones. Si el complemento falla al registrarse, se ve en el log y no rompe el resto de la app.
- **No existe paquete para cualquier versión.** Si LATAS lleva una versión de llama.cpp sin paquete, hay que moverla a la más cercana que lo tenga.
- **Google Play** prohíbe descargar código ejecutable (camino 5); sirve para GitHub y tiendas alternativas.
- **Licencia.** Los binarios del complemento los compila llama.cpp con el SDK de Qualcomm; que puedan redistribuirlos es asunto de ese proyecto. Esto reduce lo que LATAS
  redistribuye pero **no sustituye** la pregunta a Qualcomm sobre la licencia del SDK, que sigue abierta (no hay texto de licencia en el SDK ni en la descarga).
- **Seguridad.** Se ejecuta código descargado: SHA-256 contra el digest de GitHub y rango compatible; hash fijado opcional para lanzamientos.

## Qué se necesita de ti

- Hacer la prueba A en tu teléfono y mandarme el resultado (y el log si cae a CPU).
- Seguir con la pregunta a Qualcomm.
