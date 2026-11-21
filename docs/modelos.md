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
