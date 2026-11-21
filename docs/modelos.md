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

### Lo que está en preparación y no se ha publicado

- **SDXL (DreamShaper XL v2 Turbo) en NPU:** el UNet se parte en tres grafos y la cadena de herramientas se verificó con un
  modelo pequeño, pero **no hay ningún binario del modelo real** ni nada subido (`docs/npu-sdxl.md`).
- Los demás modelos de la app (Lite, XL, DS XL, Z-Image, SD 1.5 y 2.1 de Qualcomm, los de texto) **no son nuestros**: se
  descargan de sus repositorios originales, sin modificar (sección 2).

## 2. Otros modelos que usa la app (sin modificar)

Imagen:

| opción | origen | tamaño | licencia (resumen) |
|---|---|---|---|
| SD-Turbo (Lite) | `Green-Sky/SD-Turbo-GGUF` | 2,0 GB | Stability AI, ver su tarjeta |
| SDXL-Turbo (XL) | `OlegSkutte/sdxl-turbo-GGUF` | 4,1 GB | no comercial |
| DreamShaper XL Turbo | `off-grid-ai/dreamshaper-xl-v2-turbo-GGUF` | 4,2 GB | openrail++ (comercial permitido) |
| Z-Image Turbo | `leejet/Z-Image-Turbo-GGUF` (+ Qwen3-4B + VAE Flux) | 6,2 GB | Apache-2.0 |
| SD 1.5 · NPU, SD 2.1 · NPU | Qualcomm AI Hub | 0,7 / 0,9 GB | CreativeML Open RAIL-M / Open RAIL++-M |

Texto (`llama/ModelCatalog.kt`): Qwen3-VL 2B/4B/8B, Qwen3.5 4B, Gemma 4 E2B/E4B/12B (QAT), LFM2.5 8B-A1B, y las variantes
Q4_0 de Qwen3-VL para la GPU.

## 3. Recomendaciones

Las medidas son de tu Galaxy Z Fold 5 (Snapdragon 8 Gen 2, 12 GB) o lo indico como estimación. Lo que no se ha medido en el
móvil está marcado.

### Imágenes

| necesitas | usa | por qué |
|---|---|---|
| Rapidez, para probar o para vídeos | **SD 2.1 · NPU** o **DreamShaper 8 · NPU** | unos segundos por imagen, a 512 px (con ampliación a 1024 con Real-ESRGAN). DreamShaper 8 debería dar mejores caras y manos que SD 2.1, **pero está sin probar en el NPU del móvil**: compáralo con SD 2.1 con el mismo prompt y quédate con el que prefieras |
| Calidad máxima sin importar el tiempo | **Z-Image Turbo** con la GPU activada | la mejor anatomía de la lista. Medido: 68 s/paso en la GPU frente a 492 s/paso en la CPU, por eso la GPU es lo predeterminado. Para velocidad, `--steps` más bajo |
| Calidad buena en CPU, uso comercial | **DreamShaper XL Turbo** | 768 px, mucho mejor que SDXL-Turbo, licencia comercial |
| Sin descargar mucho, en CPU | **SD-Turbo (Lite)** | 2 GB, 1-3 minutos por imagen |
| Vídeos con muchas diapositivas | **un modelo NPU** | una imagen por diapositiva: con CPU o Z-Image tardaría horas |

Otros:
- **SD 1.5 · NPU**: el más rápido y el más flojo; solo si necesitas la menor espera.
- **SDXL-Turbo**: no lo uses para nada comercial (licencia no comercial).

Los modelos NPU escriben mejor con prompts cortos en inglés de etiquetas; el bot ya los reescribe así.

### Texto

Estimación a partir del tamaño y del tipo de modelo, no de mediciones de calidad:

| necesitas | usa |
|---|---|
| Uso diario, buen equilibrio en 12 GB | **Qwen3.5 4B** (3,3 GB, texto + visión) o **Qwen3-VL 8B** (6,1 GB, muy bueno en español) |
| Máxima calidad de respuesta | **Gemma 4 12B QAT** (7,2 GB; deja poca RAM libre: no cabe junto a un modelo de imágenes y el bot lo descarga mientras dibuja) |
| Rapidez | **Qwen3-VL 2B** o **LFM2.5 8B-A1B** (MoE, solo texto, el más rápido de su tamaño en CPU) |
| Con modelo de imágenes NPU sin descargar el de texto | un modelo pequeño (2B-4B), para que el bot conserve la RAM libre necesaria (≈ 3,6 GB) y no recargue |

### Combinaciones que recomiendo

1. **Uso general:** Qwen3.5 4B + DreamShaper 8 · NPU (o SD 2.1 · NPU si no te convence). Ambos caben a la vez, así el modelo
   de texto no se descarga entre imágenes ni vídeos.
2. **Calidad de imagen:** Qwen3.5 4B o Qwen3-VL 8B + Z-Image Turbo con GPU. Cada imagen tarda mucho y el modelo de texto se
   descarga y recarga.
3. **Mínimos recursos:** Qwen3-VL 2B + SD-Turbo (Lite).

Pendiente de medir en el móvil: la carga parcial del texto en NPU (`/bench` comparado con la CPU), DreamShaper 8 en NPU y
el tiempo de carga de Z-Image con la caché de kernels ya caliente.

## 4. Licencias de cada modelo y sus restricciones

Verificado el 2026-11-21 en la ficha de cada repositorio de Hugging Face (etiqueta de licencia) y, para Stability AI y
Liquid AI, en el texto de la licencia. **No es asesoramiento legal.**

| modelo | licencia | ¿uso comercial? | restricciones principales |
|---|---|---|---|
| Qwen3-VL 2B / 4B / 8B, Qwen3.5 4B, Qwen3-4B (codificador de Z-Image) | Apache-2.0 | sí | conservar el aviso de licencia; sin garantía |
| Gemma 4 (E2B, E4B, 12B) | Apache-2.0 según la ficha (enlaza a su página `gemma_4_license`) | sí | ver abajo: no pude abrir esa página, solo la ficha |
| Z-Image Turbo y su VAE (Flux ae) | Apache-2.0 | sí | conservar el aviso |
| TAESD, TAESDXL, TAEF1 | MIT | sí | conservar el aviso |
| Whisper (whisper.cpp) | MIT | sí | conservar el aviso |
| Real-ESRGAN x4plus (Qualcomm) | BSD-3-Clause | sí | conservar el aviso, no usar el nombre de los autores para promocionar |
| DreamShaper XL v2 Turbo | OpenRAIL++ | sí | restricciones de uso (abajo) |
| SD 1.5, SD 2.1 (Qualcomm), DreamShaper 8 (y nuestro DS8 NPU) | CreativeML OpenRAIL-M (la ficha de Qualcomm SD 2.1 dice OpenRAIL-M; la app lo llama Open RAIL++-M, **conviene corregirlo**) | sí | restricciones de uso (abajo) |
| SD-Turbo | Stability AI Community License | **solo si facturas menos de 1 M$ al año** | registro, atribución, no entrenar otros modelos (abajo) |
| SDXL-Turbo | La ficha dice `sai-nc-community`; su `LICENSE.md` actual es la misma Community License de SD-Turbo | ver abajo | ver abajo |
| LFM2.5 8B-A1B | LFM Open License v1.0 (basada en Apache-2.0) | **solo si facturas menos de 10 M$ al año** | límite de ingresos (abajo) |

### Restricciones, una por una

- **Apache-2.0 / MIT / BSD-3:** casi ninguna. Hay que mantener el aviso de copyright y la licencia al redistribuir. Apache-2.0
  además concede patentes. No tienen restricciones de uso ni de ingresos.
- **CreativeML OpenRAIL-M y OpenRAIL++:** permiten uso comercial, modificar y redistribuir, pero **el modelo no puede usarse
  para ciertas cosas** (Anexo A) y quien lo reciba debe aceptar las mismas restricciones. Las que recuerdo: incumplir la ley,
  explotar o dañar a menores, generar información falsa para hacer daño, datos personales para dañar a alguien, difamar o
  acosar, discriminar, decisiones automáticas con efectos legales, consejo médico, predicción de delitos y uso militar. Las
  imágenes que generas son tuyas. Si redistribuyes el modelo (como nuestro `dreamshaper-8-npu`) debes incluir la licencia y
  declarar los cambios, que ya hacemos. Esta lista es de memoria: lee el Anexo A del texto antes de depender de ella.
- **Stability AI Community License (SD-Turbo y, por su LICENSE.md actual, SDXL-Turbo):**
  - Uso de investigación o no comercial (también personal): libre.
  - Uso comercial: hay que **registrarse en Stability AI** y se permite solo mientras tú y tus afiliadas **facturéis menos de
    1.000.000 USD al año**. Al superarlo, la licencia termina y hay que pedir una empresarial.
  - Si redistribuyes el modelo o un producto que lo use: dar copia de la licencia, un archivo `NOTICE` con la atribución de
    Stability y mostrar «Powered by Stability AI» en la web, interfaz o documentación del producto.
  - No usar el modelo ni sus resultados para crear o mejorar otro modelo de IA generativa de base.
  - Debe cumplirse su política de uso aceptable y la ley. Las imágenes generadas son tuyas.
  - Quien reciba el modelo dentro de un producto final integrado no necesita registrarse para uso comercial.
  - **SDXL-Turbo:** la etiqueta `sai-nc-community` sugiere no comercial, pero el texto de su `LICENSE.md` es la Community
    License anterior. Tratarlo como no comercial es lo prudente hasta confirmar con Stability.
- **LFM Open License v1.0:** parte de Apache-2.0, con una limitación de uso comercial: solo vale si la empresa que lo usa
  factura **menos de 10.000.000 USD al año**; por encima, ese uso comercial no está licenciado. Las ONG cualificadas quedan
  fuera del límite para uso no comercial o de investigación.
- **Gemma 4:** la ficha de Hugging Face y la de Google dicen Apache-2.0, y eso es lo que cuenta aquí, pero su enlace de
  licencia (`ai.google.dev/gemma/docs/gemma_4_license`) no se pudo leer desde aquí. Las versiones anteriores de Gemma tenían
  términos propios con política de uso; léela antes de afirmar «sin restricciones».

### Lo que significa para LATAS

- Para **uso personal** (el caso actual) todos son utilizables sin trámites.
- Para uso **comercial** o para repartir LATAS con modelos incluidos: Stability AI (SD-Turbo, y SDXL-Turbo por prudencia) y
  LFM tienen un tope de ingresos o registro; los RAIL traen restricciones de uso que se transmiten; los Apache, MIT y BSD no.
- LATAS no incluye ningún modelo en el repositorio ni en el APK: se descargan del origen, así que cada persona acepta la
  licencia al descargarlo. Mostrar el nombre de la licencia antes de cada descarga (ya se hace en SD 1.5, SD 2.1 y DS8 NPU)
  sería buena idea para el resto.
