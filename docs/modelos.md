# Modelos de LATAS: los que hemos modificado y cuáles usar

## 1. Lo que hemos publicado en Hugging Face

Comprobado en la API de Hugging Face: la cuenta `jaygensi` tiene **un solo repositorio**,
[`jaygensi/dreamshaper-8-npu`](https://huggingface.co/jaygensi/dreamshaper-8-npu). Es el único modelo modificado
que la app descarga de nosotros (`ImageVariant.NPUDS`, "DreamShaper 8 · NPU").

| archivo | chip | tamaño |
|---|---|---|
| `dreamshaper8-npu-sm8550.zip` | Snapdragon 8 Gen 2 (Hexagon v73) | 919 MB |
| `dreamshaper8-npu-sm8650.zip` | Snapdragon 8 Gen 3 (v75) | 920 MB |
| `dreamshaper8-npu-sm8750.zip` | Snapdragon 8 Elite (v79) | 920 MB |
| `dreamshaper8-npu-sm8850.zip` | Snapdragon 8 Elite Gen 5 (v81) | 921 MB |

Más `README.md` (la ficha del modelo, origen en `tools/npu_finetune/hf_model_card.md`), `LICENSE.txt` y
`LICENSE-CLIP.txt`. Cada zip lleva `text_encoder.bin`, `unet.bin` y `vae.bin`. Un binario de contexto solo carga en la
generación de NPU para la que se compiló, por eso hay uno por chip; la app descarga solo el de tu móvil.

### Qué es y qué se cambió respecto al original

- **Base:** [DreamShaper 8](https://huggingface.co/Lykon/dreamshaper-8) de Lykon, un ajuste fino de Stable Diffusion 1.5
  (mejores caras, manos y anatomía). Qualcomm solo publica el SD 1.5 base, así que el UNet, el codificador de texto CLIP y
  el decodificador VAE se convirtieron aquí.
- **Cambios:** exportados de diffusers a ONNX (entradas NHWC); cuantizados con QAIRT 2.51 a pesos de 8 bits y activaciones
  de 16 bits (w8a16); en el UNet los pesos se redondearon con GPTQ y las 12 convoluciones más sensibles se dejaron a
  16 bits; compilados a binarios de contexto HTP.
- **Calidad medida** en el simulador x86 de Qualcomm (no en un móvil), con prompts no usados en la calibración: error
  relativo del UNet frente a fp32 de 0,9-2,7 % según el instante, similitud coseno media del codificador de texto de 0,991
  y VAE a 53-56 dB de PSNR.
- **Licencia:** CreativeML Open RAIL-M (la de SD 1.5 y DreamShaper 8). Los archivos son obras derivadas: valen las
  restricciones de uso del apartado 5 y del Anexo A, y quien los reciba debe aceptarlas. El uso comercial está permitido
  dentro de esos términos. Los scripts que los generaron están en `tools/npu_finetune/` (guía: `docs/npu-finetune.md`).

### Qué NO está verificado

- **Ninguna de las cuatro compilaciones se ha ejecutado todavía en un móvil real.** La calidad es la del simulador. Solo
  una imagen en el teléfono lo confirma.
- Para v75, v79 y v81 solo se comprobó en el simulador el codificador de texto; el UNet y el VAE se compilaron del mismo
  modelo cuantizado.
- Si el chip del móvil no está en la lista, la app no encuentra una descarga para él (`NpuSupport.modelUrl` devuelve null) y no ofrece la opción.

### Codificador del VAE para fotos en el NPU (publicado)

`vae-encoder-{sm8550,sm8650,sm8750,sm8850}.bin` (≈ 42 MB cada uno): el codificador del VAE de Stable Diffusion 1.x para el NPU,
común a SD 1.5, SD 2.1 y DreamShaper 8, que permite partir de una foto. Licencia CreativeML Open RAIL-M (derivado de SD 1.5).
Calidad en el simulador x86 (no en móvil): similitud coseno 1,0000 y error relativo del 0,8-1,1 % frente a fp32. La app lo busca en
`huggingface.co/jaygensi/sd-vae-encoder-npu` (subido el 2026-11-21 con la ficha y la licencia; ficha fuente en
`tools/npu_finetune/hf_model_card_vae_encoder.md`). Sin probar en un móvil.

### Lo que está en preparación y no se ha publicado

- **SDXL (DreamShaper XL v2 Turbo) en NPU:** el UNet se parte en tres grafos y la cadena de herramientas se verificó con un
  modelo pequeño, pero **no hay ningún binario del modelo real** ni nada subido (`docs/npu-sdxl.md`).
- Los demás modelos de la app (DS XL, Z-Image, SD 1.5 y 2.1 de Qualcomm, los de texto) **no son nuestros**: se
  descargan de sus repositorios originales, sin modificar (sección 2).

## 2. Otros modelos que usa la app (sin modificar)

Imagen:

| opción | origen | tamaño | licencia (resumen) |
|---|---|---|---|
| DreamShaper XL Turbo | `off-grid-ai/dreamshaper-xl-v2-turbo-GGUF` | 4,2 GB | openrail++ (comercial permitido) |
| RealVisXL V5.0 Lightning | `off-grid-ai/realvisxl-v5.0-lightning-GGUF` | 4,2 GB | openrail++ (comercial permitido) |
| Z-Image Turbo | `leejet/Z-Image-Turbo-GGUF` (+ Qwen3-4B + VAE Flux) | 6,2 GB | Apache-2.0 |
| SD 1.5 · NPU, SD 2.1 · NPU | Qualcomm AI Hub | 0,7 / 0,9 GB | CreativeML Open RAIL-M / Open RAIL++-M |

Texto (`llama/ModelCatalog.kt`): Qwen3-VL 2B/4B/8B, Qwen3.5 4B, Gemma 4 E2B/E4B/12B (QAT), y las variantes
Q4_0 de Qwen3-VL para la GPU.

## 3. Recomendaciones

Las medidas son de tu Galaxy Z Fold 5 (Snapdragon 8 Gen 2, 12 GB) o lo indico como estimación. Lo que no se ha medido en el
móvil está marcado.

### Imágenes

| necesitas | usa | por qué |
|---|---|---|
| Rapidez, para probar o para vídeos | **SD 2.1 · NPU** o **DreamShaper 8 · NPU** | unos segundos por imagen, a 512 px (con ampliación a 1024 con Real-ESRGAN). DreamShaper 8 debería dar mejores caras y manos que SD 2.1, **pero está sin probar en el NPU del móvil**: compáralo con SD 2.1 con el mismo prompt y quédate con el que prefieras |
| Calidad máxima sin importar el tiempo | **Z-Image Turbo** con la GPU activada | la mejor anatomía de la lista. Medido: 68 s/paso en la GPU frente a 492 s/paso en la CPU, por eso la GPU es lo predeterminado. Para velocidad, `--steps` más bajo |
| Personas y caras fotorrealistas en CPU/GPU | **RealVisXL V5.0 Lightning** | fotorrealista, 5 pasos; sin versión NPU |
| Calidad buena en CPU, uso comercial | **DreamShaper XL Turbo** | 768 px, licencia comercial |
| Vídeos con muchas diapositivas | **un modelo NPU** | una imagen por diapositiva: con CPU o Z-Image tardaría horas |

Otros:
- **SD 1.5 · NPU**: el más rápido y el más flojo; solo si necesitas la menor espera.

Los modelos NPU escriben mejor con prompts cortos en inglés de etiquetas; el bot ya los reescribe así.

### Texto

Estimación a partir del tamaño y del tipo de modelo, no de mediciones de calidad:

| necesitas | usa |
|---|---|
| Uso diario, buen equilibrio en 12 GB | **Qwen3.5 4B** (3,3 GB, texto + visión) o **Qwen3-VL 8B** (6,1 GB, muy bueno en español) |
| Mejor que el 4B sin pasar de ≈ 6 GB | **Qwen3.5 9B** (Q4_0, 5,4 GB + 0,9 GB de visión; según Qwen MMLU-Pro 82,5 frente a 79,1 y LiveCodeBench 65,6 frente a 55,8; va a la mitad de velocidad que el 4B) |
| Máxima calidad de respuesta | **Gemma 4 12B QAT** (7,2 GB; deja poca RAM libre: no cabe junto a un modelo de imágenes y el bot lo descarga mientras dibuja) |
| Rapidez | **Qwen3-VL 2B** |
| Con modelo de imágenes NPU sin descargar el de texto | un modelo pequeño (2B-4B), para que el bot conserve la RAM libre necesaria (≈ 3,6 GB) y no recargue |

### Combinaciones que recomiendo

1. **Uso general:** Qwen3.5 4B + DreamShaper 8 · NPU (o SD 2.1 · NPU si no te convence). Ambos caben a la vez, así el modelo
   de texto no se descarga entre imágenes ni vídeos.
2. **Calidad de imagen:** Qwen3.5 4B o Qwen3-VL 8B + Z-Image Turbo con GPU. Cada imagen tarda mucho y el modelo de texto se
   descarga y recarga.
3. **Mínimos recursos:** Qwen3-VL 2B + SD 2.1 · NPU (solo en móviles con NPU compatible).

Pendiente de medir en el móvil: la carga parcial del texto en NPU (`/bench` comparado con la CPU), DreamShaper 8 en NPU y
el tiempo de carga de Z-Image con la caché de kernels ya caliente.

## 4. Licencias de cada modelo y sus restricciones

Verificado el 2026-11-21 en la ficha de cada repositorio de Hugging Face (etiqueta de licencia) y, para Stability AI, en el
texto de la licencia. SD-Turbo, SDXL-Turbo (Stability AI) y LFM2.5 (Liquid AI) se quitaron de la app por su licencia: ver «Removed models» en el README, con instrucciones para volver a añadirlos. **No es asesoramiento legal.**

| modelo | licencia | ¿uso comercial? | restricciones principales |
|---|---|---|---|
| Qwen3-VL 2B / 4B / 8B, Qwen3.5 4B, Qwen3-4B (codificador de Z-Image) | Apache-2.0 | sí | conservar el aviso de licencia; sin garantía |
| Gemma 4 (E2B, E4B, 12B) | Apache-2.0 según la ficha (enlaza a su página `gemma_4_license`) | sí | ver abajo: no pude abrir esa página, solo la ficha |
| Z-Image Turbo y su VAE (Flux ae) | Apache-2.0 | sí | conservar el aviso |
| TAESD, TAESDXL, TAEF1 | MIT | sí | conservar el aviso |
| Whisper (whisper.cpp) | MIT | sí | conservar el aviso |
| Real-ESRGAN x4plus (Qualcomm) | BSD-3-Clause | sí | conservar el aviso, no usar el nombre de los autores para promocionar |
| DreamShaper XL v2 Turbo | OpenRAIL++ | sí | restricciones de uso (abajo) |
| SD 1.5, SD 2.1 (Qualcomm), DreamShaper 8 (y nuestro DS8 NPU) | CreativeML OpenRAIL-M (la app ya lo etiqueta así también para SD 2.1) | sí | restricciones de uso (abajo) |

### Restricciones, una por una

- **Apache-2.0 / MIT / BSD-3:** casi ninguna. Hay que mantener el aviso de copyright y la licencia al redistribuir. Apache-2.0
  además concede patentes. No tienen restricciones de uso ni de ingresos.
- **CreativeML OpenRAIL-M y OpenRAIL++:** permiten uso comercial, modificar y redistribuir, pero **el modelo no puede usarse
  para ciertas cosas** (Anexo A) y quien lo reciba debe aceptar las mismas restricciones. Las que recuerdo: incumplir la ley,
  explotar o dañar a menores, generar información falsa para hacer daño, datos personales para dañar a alguien, difamar o
  acosar, discriminar, decisiones automáticas con efectos legales, consejo médico, predicción de delitos y uso militar. Las
  imágenes que generas son tuyas. Si redistribuyes el modelo (como nuestro `dreamshaper-8-npu`) debes incluir la licencia y
  declarar los cambios, que ya hacemos. Esta lista es de memoria: lee el Anexo A del texto antes de depender de ella.
- **Gemma 4:** la ficha de Hugging Face y la de Google dicen Apache-2.0, y eso es lo que cuenta aquí, pero su enlace de
  licencia (`ai.google.dev/gemma/docs/gemma_4_license`) no se pudo leer desde aquí. Las versiones anteriores de Gemma tenían
  términos propios con política de uso; léela antes de afirmar «sin restricciones».

### Lo que significa para LATAS

- Para **uso personal** (el caso actual) todos son utilizables sin trámites.
- Para uso **comercial** o para repartir LATAS con modelos incluidos: los RAIL traen restricciones de uso que se transmiten; los Apache, MIT y BSD no.
- LATAS no incluye ningún modelo en el repositorio ni en el APK: se descargan del origen, así que cada persona acepta la
  licencia al descargarlo. Mostrar el nombre de la licencia antes de cada descarga (ya se hace en SD 1.5, SD 2.1 y DS8 NPU)
  sería buena idea para el resto.

### Modelos retirados

SD-Turbo, SDXL-Turbo (Stability AI Community License: uso comercial con registro y por debajo de 1 M$ de ingresos al año, atribución,
no entrenar otros modelos; la licencia de SDXL-Turbo es ambigua) y LFM2.5 (LFM Open License: uso comercial solo por debajo de 10 M$
de ingresos) se quitaron de la app. Detalles, y cómo volver a añadirlos, en el README («Removed models»). Sus archivos, si ya
estaban descargados, aparecen marcados como «retirados» en «Ver archivos de modelos» para poder borrarlos.
