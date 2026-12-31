# Modelos de LATAS: los que hemos modificado y cuáles usar

## 1. Lo que hemos publicado en Hugging Face

Comprobado en la API de Hugging Face (2026-11-22): la cuenta `jaygensi` tiene **tres repositorios públicos**:
[`jaygensi/dreamshaper-8-npu`](https://huggingface.co/jaygensi/dreamshaper-8-npu) (`ImageVariant.NPUDS`, "DreamShaper 8 · NPU"),
[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu) (`ImageVariant.NPUXL`,
"DreamShaper XL · NPU", más abajo) y `jaygensi/sd-vae-encoder-npu` (el codificador del VAE para fotos). Los dos primeros son los
modelos modificados que la app descarga de nosotros; esta sección empieza por DreamShaper 8.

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

### CyberRealistic XL + Lightning en el NPU (experimental)

[`jaygensi/cyberrealistic-xl-lightning-npu`](https://huggingface.co/jaygensi/cyberrealistic-xl-lightning-npu): CyberRealistic XL v10 (Cyberdelia) con la LoRA de 8 pasos
de SDXL-Lightning (ByteDance) fusionada, a 768 y a 1024 px, solo para Snapdragon 8 Gen 2 (sm8550). **Licencias abiertas**: CreativeML Open RAIL-M (CyberRealistic XL, según
su ficha de Hugging Face) y Open RAIL++-M (SDXL-Lightning y SDXL); uso comercial permitido dentro de sus restricciones de uso. En la app: **CyberRealistic XL + Lightning · NPU**
(`ImageVariant.NPUXLL` y `NPUXLL1K`). Sin probar en un teléfono por quien lo documenta. La versión anterior con DMD2 (CC BY-NC 4.0, no comercial) se retiró de la app y de este repositorio.

### CyberRealistic v9 en el NPU (publicado el 2026-11-22)

[`jaygensi/cyberrealistic-npu`](https://huggingface.co/jaygensi/cyberrealistic-npu): [CyberRealistic v9](https://huggingface.co/cyberdelia/CyberRealistic)
de Cyberdelia (archivo `CyberRealistic_V9_FP16.safetensors`), un ajuste fino fotorrealista de SD 1.5, mismo contrato y mismo tamaño que DreamShaper 8.
Cómo se hizo y todos los números: `docs/npu-cyberrealistic.md` (sección «Results»). En la app es la opción **NPU Cyber** (`ImageVariant.NPUCY`, clave `npucy`, 28 pasos, guía 6,5), añadida en la Parte B; sin compilar ni probar en un móvil.

| archivo | chip | tamaño |
|---|---|---|
| `cyberrealistic-npu-sm8550.zip` | Snapdragon 8 Gen 2 (Hexagon v73) | 919 MB |
| `cyberrealistic-npu-sm8650.zip` | Snapdragon 8 Gen 3 (v75) | 920 MB |
| `cyberrealistic-npu-sm8750.zip` | Snapdragon 8 Elite (v79) | 920 MB |
| `cyberrealistic-npu-sm8850.zip` | Snapdragon 8 Elite Gen 5 (v81) | 921 MB |

- **Cambios:** los mismos que en DreamShaper 8 (ONNX, w8a16 con pesos por fila, GPTQ, 12 convoluciones a 16 bits, calibración con 96 muestras, 64 de ellas de personas). Se mantuvo el *clip skip* 1.
- **Calidad medida** en el simulador x86 (no en un móvil), con muestras no usadas en la calibración: error relativo del UNet 0,99 / 1,59 / 2,73 % (t = 299 / 37 / 3), coseno medio del codificador de texto 0,994, VAE a 52,7 y 59,4 dB.
- **Codificador del VAE para fotos:** el del checkpoint es idéntico bit a bit al de SD 1.5, así que sirve el compartido (`sd-vae-encoder-npu`).
- **Licencia:** CreativeML Open RAIL-M. El repositorio de origen declara `creativeml-openrail-m` en sus metadatos pero su texto dice «Open RAIL++-M»; ambas permiten el uso comercial con restricciones de uso. No es asesoramiento legal.
- **No verificado:** ninguna compilación se ha ejecutado en un móvil; para v75, v79 y v81 solo se simuló el codificador de texto.

### Codificador del VAE para fotos en el NPU (publicado)

`vae-encoder-{sm8550,sm8650,sm8750,sm8850}.bin` (≈ 42 MB cada uno): el codificador del VAE de Stable Diffusion 1.x para el NPU,
común a SD 1.5, SD 2.1 y DreamShaper 8, que permite partir de una foto. Licencia CreativeML Open RAIL-M (derivado de SD 1.5).
Calidad en el simulador x86 (no en móvil): similitud coseno 1,0000 y error relativo del 0,8-1,1 % frente a fp32. La app lo busca en
`huggingface.co/jaygensi/sd-vae-encoder-npu` (subido el 2026-11-21 con la ficha y la licencia; ficha fuente en
`tools/npu_finetune/hf_model_card_vae_encoder.md`). Sin probar en un móvil.

### DreamShaper XL v2 Turbo en el NPU (publicado el 2026-11-22)

[`jaygensi/dreamshaper-xl-v2-turbo-npu`](https://huggingface.co/jaygensi/dreamshaper-xl-v2-turbo-npu), `ImageVariant.NPUXL`
("DreamShaper XL · NPU"). Cómo se hizo y los números completos: `docs/npu-sdxl.md`.

| archivo | chip | tamaño |
|---|---|---|
| `dreamshaper-xl-npu-sm8550.zip` | Snapdragon 8 Gen 2 (Hexagon v73) | 3,73 GB |
| `dreamshaper-xl-npu-sm8650.zip` | Snapdragon 8 Gen 3 (v75) | 3,73 GB |
| `dreamshaper-xl-npu-sm8750.zip` | Snapdragon 8 Elite (v79) | 3,72 GB |
| `dreamshaper-xl-npu-sm8850.zip` | Snapdragon 8 Elite Gen 5 (v81) | 3,73 GB |

Cada zip lleva seis binarios (`text_encoder.bin`, `text_encoder_2.bin`, `unet_1.bin`, `unet_2.bin`, `unet_3.bin`, `vae.bin`),
`LICENSE.txt`, `LICENSE-CLIP.txt`, `LICENSE-OPENCLIP.txt` y la ficha. El repositorio añade `LICENSE-LATAS-AGPL-3.0.txt`,
`NOTICE-LATAS.txt` y la ficha con la tabla por chip y la explicación de qué licencia vale para qué.

- **Base:** [DreamShaper XL v2 Turbo](https://huggingface.co/Lykon/dreamshaper-xl-v2-turbo) de Lykon (ajuste fino de SDXL base 1.0),
  a 768 px, 4 pasos, guía 2. El UNet (2,6 B de parámetros) se parte en tres grafos para que cada uno tenga el tamaño de un UNet de SD 1.5.
- **Cambios:** exportado de diffusers a ONNX; cuantizado con QAIRT 2.51 a pesos de 8 bits y activaciones de 16 bits; en el UNet los
  pesos se redondearon con GPTQ y las 30 convoluciones más sensibles se dejaron a 16 bits; en el VAE, las 12 más sensibles; los
  dos codificadores de texto con tablas de embeddings a 16 bits (el de OpenCLIP bigG está escrito a mano con operaciones simples);
  compilado a binarios de contexto HTP.
- **Calidad medida** en el simulador x86 de Qualcomm (no en un móvil), con entradas no usadas en la calibración: error relativo del UNet
  frente a fp32 de 0,11 / 0,29 / 0,70 / 1,07 % en los instantes 999 / 687 / 146 / 0; similitud coseno de 0,996 (CLIP-L) y 0,9997
  (bigG); VAE a 42,6 dB de PSNR. Una imagen completa con el mismo prompt y semilla es **la misma imagen** que la de fp32 con
  diferencias pequeñas (color de ojos, textura fina; 21 dB de PSNR).
- **Licencia:** CreativeML Open RAIL++-M (la de SDXL y DreamShaper XL), más avisos MIT de CLIP (OpenAI) y OpenCLIP (LAION). Mismas
  condiciones que en DreamShaper 8: restricciones de uso transmitidas, licencia incluida, cambios declarados.

**Qué NO está verificado:** nunca se ha ejecutado en un móvil real; la velocidad y la memoria están sin medir (tres grafos que suman
2,7 GB, y el límite de memoria que acepta el HTP en v73 no se conoce). Para v75, v79 y v81 solo se comprobaron en el simulador los
codificadores de texto (el UNet y el VAE son el mismo modelo cuantizado, compilado para su chip; la reconstrucción del cuantizado dio
binarios idénticos bit a bit). NPU XL no admite partir de una foto ni encadenar imágenes en `/video` (el codificador del VAE del NPU
es el de SD 1.x a 512 px), y la descarga necesita ≈ 7,8 GB libres (el zip y el modelo descomprimido).

### Los demás modelos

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
| Personas y caras fotorrealistas en CPU/GPU | **RealVisXL V5.0 Lightning** | fotorrealista, 5 pasos; sin versión NPU todavía (ver NPU XL) |
| Calidad buena en CPU, uso comercial | **DreamShaper XL Turbo** | 768 px, licencia comercial |
| Calidad SDXL en el NPU | **DreamShaper XL · NPU** | el mismo modelo a 768 px en 4 pasos, pero **sin probar en un móvil**: velocidad y memoria sin medir, ocupa 3,7 GB y no admite fotos de partida |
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
| Whisper (whisper.cpp; modelo base q5_1, descarga opcional a petición) | MIT | sí | conservar el aviso |
| TinyASR (Telegram; motor de voz por defecto: biblioteca y modelos del paquete en-es-it-pt) | Apache-2.0 (relicenciado desde GPL-3.0; usamos un commit posterior, `c2e03f26`) | sí | conservar el aviso y la licencia; sin garantía. Entrenado sobre todo con YODAS v3 (CC BY 3.0, atribución: ver NOTICE). No usar el nombre ni el logotipo de Telegram |
| Silero VAD (dentro de TinyASR) | MIT | sí | conservar el aviso (`licenses/SILERO-VAD-MIT.txt`) |
| tinylid, identificador de idioma de TinyASR (4 bits, derivado del codificador de Whisper tiny) | Apache-2.0 (TinyASR); Whisper es MIT | sí | conservar también el aviso de OpenAI Whisper (`licenses/OPENAI-WHISPER-MIT.txt`) |
| EmbeddingGemma 2 (búsqueda semántica de los documentos; descarga opcional) | Apache-2.0 (ficha de `google/embeddinggemma-2`; texto en `licenses/EMBEDDINGGEMMA-2-APACHE-2.0.txt`) | sí | conservar el aviso. **No** es el EmbeddingGemma de 2025 (300M), que va con las «Gemma Terms of Use» (condiciones de uso con política de uso prohibido que habría que trasladar a quien lo reciba): ese no se usa |
| Real-ESRGAN x4plus (Qualcomm) | BSD-3-Clause | sí | conservar el aviso, no usar el nombre de los autores para promocionar |
| DreamShaper XL v2 Turbo (y nuestro XL NPU) | OpenRAIL++ | sí | restricciones de uso (abajo) |
| CLIP ViT-L/14 (OpenAI) y OpenCLIP ViT-bigG/14 (LAION), dentro de nuestro XL NPU | MIT | sí | conservar el aviso de copyright (`LICENSE-CLIP.txt`, `LICENSE-OPENCLIP.txt` en cada zip) |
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
- **La licencia de LATAS (AGPL v3, `LICENSE` y `NOTICE`) no es la de los modelos.** La AGPL cubre el software (la app, el motor y los
  scripts de `tools/npu_finetune/`); los modelos que publicamos en Hugging Face son obras derivadas de modelos ajenos y conservan **su**
  licencia (OpenRAIL-M / OpenRAIL++-M, con restricciones de uso). No se pueden poner bajo la AGPL: la AGPL no permite añadir
  restricciones y las de uso de OpenRAIL lo son. `COMMERCIAL.md` trata solo del software: no cambia las licencias de los modelos. El
  repositorio de XL en Hugging Face lleva el texto de la AGPL, la parte de `NOTICE` que atañe al software y esta misma explicación.
- LATAS no incluye ningún modelo en el repositorio ni en el APK: se descargan del origen, así que cada persona acepta la
  licencia al descargarlo. Mostrar el nombre de la licencia antes de cada descarga (ya se hace en SD 1.5, SD 2.1 y DS8 NPU)
  sería buena idea para el resto.

### Modelos retirados

SD-Turbo, SDXL-Turbo (Stability AI Community License: uso comercial con registro y por debajo de 1 M$ de ingresos al año, atribución,
no entrenar otros modelos; la licencia de SDXL-Turbo es ambigua) y LFM2.5 (LFM Open License: uso comercial solo por debajo de 10 M$
de ingresos) se quitaron de la app. Detalles, y cómo volver a añadirlos, en el README («Removed models»). Sus archivos, si ya
estaban descargados, aparecen marcados como «retirados» en «Ver archivos de modelos» para poder borrarlos.

## 5. Cómo funcionan los modelos NPU (explicación sencilla)

Un modelo de imágenes no es un solo archivo: es una cadena de redes que se ejecutan una detrás de otra. Los modelos NPU de LATAS
tienen cada red en su propio archivo `.bin` (un «binario de contexto» de Qualcomm: la red ya compilada para el NPU del móvil).

### La cadena, y qué archivo es cada pieza

1. **Codificador(es) de texto** convierten el prompt en números que la imagen puede «entender». El texto se corta a 77 palabras-trozo.
2. **UNet:** parte de ruido y lo va limpiando en pasos. En cada paso se ejecuta **dos veces** (una con tu prompt y otra con el
   prompt negativo) y se mezclan los resultados: eso es la «guía» (CFG). A más guía, más obedece al prompt.
3. **VAE (decodificador):** convierte el resultado de la UNet (un «dibujo comprimido») en la imagen final.
4. **Codificador del VAE** (solo para fotos): hace el camino inverso, para empezar a dibujar a partir de una foto.

| modelo (repositorio) | archivos de cada zip | tamaño de imagen | pasos / guía | codificadores de texto |
|---|---|---|---|---|
| DreamShaper 8 · NPU (`dreamshaper-8-npu`) | `text_encoder.bin`, `unet.bin`, `vae.bin` | 512 px | 30 pasos, guía 7 | uno (CLIP, 768 números por palabra) |
| CyberRealistic v9 · NPU (`cyberrealistic-npu`, opción NPU Cyber) | `text_encoder.bin`, `unet.bin`, `vae.bin` | 512 px | 28 pasos, guía 6,5 | uno (CLIP, 768 números por palabra) |
| DreamShaper XL · NPU (`dreamshaper-xl-v2-turbo-npu`) | `text_encoder.bin`, `text_encoder_2.bin`, `unet_1.bin`, `unet_2.bin`, `unet_3.bin`, `vae.bin` | 768 px | 4 pasos, guía 2 | dos (CLIP y OpenCLIP bigG, que se juntan en 2048 números) |
| Codificador para fotos (`sd-vae-encoder-npu`) | un `.bin` por chip | 512 px | — | — |

**Por qué XL tiene tres UNet y dos codificadores:** SDXL es unas 3 veces más grande que SD 1.5 (la UNet tiene 2.600 millones de
parámetros) y usa dos codificadores de texto a la vez. Una sola red de 2,6 GB era arriesgada para el NPU del Snapdragon 8 Gen 2 y
el cuantizador necesita ≈ 14 GB de RAM por cada ≈ 0,9 mil millones de parámetros, así que se parte en tres redes («grafos») cortadas en
límites de bloque; el motor las ejecuta en secuencia y se pasa los resultados intermedios por nombre. Los 4 pasos con guía 2 son
los de DreamShaper XL «Turbo», un modelo entrenado para dibujar en muy pocos pasos.

**Por qué hay un zip por chip:** un binario de contexto solo carga en la generación de NPU (Hexagon v73, v75, v79, v81) para la que
se compiló. La red cuantizada es la misma para todos; lo único que cambia es el último paso, la compilación, y por eso los
tamaños difieren un poco. La app descarga solo el zip de tu móvil.

### Qué es «cuantizar» y qué se hizo (w8a16)

El modelo original guarda cada número con mucha precisión (32 bits). Para que quepa y corra rápido en el NPU se guardan los **pesos**
con 8 bits (256 valores posibles por canal) y las **activaciones** (los números que fluyen por dentro) con 16 bits (65.536 valores):
«w8a16». Cuantizar siempre pierde algo; lo que hicimos para perder menos:

- **Calibración** con ejemplos reales del propio modelo (los rangos de los números se miden en uso real, no se adivinan).
- **GPTQ:** al redondear los pesos a 8 bits, en vez de redondear cada uno por separado se elige el redondeo que menos cambia la
  salida de cada capa con datos reales.
- **Capas sensibles a 16 bits:** unas pocas capas (las que más error causan al cuantizarse solas) se dejan con pesos de 16 bits. Es
  un poco más de tamaño a cambio de menos error.
- **Un VAE y codificadores propios:** los de Qualcomm no se pueden redistribuir sueltos, y el VAE de un ajuste fino puede no ser el del modelo base (en DreamShaper 8 no lo es: con el de Qualcomm salía más contraste y saturación, y 28-31 dB de PSNR frente a 53-56 dB con el nuestro).

### Cómo leer los números de calidad

- **Error relativo frente a fp32:** cuánto se parece la salida del modelo cuantizado a la del original sin cuantizar. 1 % significa que
  la diferencia tiene el 1 % del tamaño de la salida. En el UNet de XL va de 0,11 % (al empezar, mucho ruido) a 1,07 % (al terminar,
  cuando se afinan los detalles y la salida es pequeña, así que el mismo error pesa más).
- **Similitud coseno** (texto): 1,0 = misma dirección; 0,996 y 0,9997 en los codificadores de XL es casi idéntico.
- **PSNR** (imágenes, en dB): más alto es más parecido. Como referencia general, por encima de ≈ 40 dB las diferencias suelen ser
  invisibles a simple vista. El VAE de XL queda en 42,6 dB.
- **Una imagen completa es otra cosa:** con el mismo prompt y semilla, la imagen del NPU de XL es **la misma imagen** que la de fp32 con
  diferencias pequeñas (color de ojos, textura fina), y solo da 21 dB. No es un fallo: los errores de cuantización son suaves y
  sistemáticos, no ruido blanco, así que sobreviven a los pasos y el muestreador de 4 pasos casi no tiene pasos posteriores para
  corregirlos (medido: ruido aleatorio del mismo tamaño solo mueve el resultado un 6,8 %, el error real un 34 %). Espera «la misma
  imagen con detalles distintos», no igualdad píxel a píxel con las imágenes de la CPU.
- **Todas las medidas son del simulador x86 de Qualcomm, no de un móvil.** El simulador ejecuta los mismos binarios, pero la
  velocidad y la memoria solo se conocen en el teléfono.

### Qué puede salir mal

- **Memoria:** XL carga tres redes que suman 2,7 GB en el NPU. Si el Snapdragon 8 Gen 2 no admite tanto, el primer intento
  fallará con un error de `LATAS_NPU` en el log; los modelos de 512 px son unas 4 veces más pequeños (0,9 GB), así que el riesgo es mucho menor (aunque DreamShaper 8 tampoco se ha probado todavía en el móvil).
- **Espacio:** descargar y descomprimir XL necesita ≈ 7,8 GB libres un rato; la app no empieza si no hay.
- **Fotos de partida:** el codificador para fotos es el de SD 1.x a 512 px: sirve para SD 1.5, SD 2.1 y DreamShaper 8, **no para XL**
  (la app lo dice en vez de fallar).
- **Chip no incluido:** si tu Snapdragon no está en la lista, la app no ofrece la descarga.

## 6. DreamShaper XL: los halos de «filtro» y la anatomía (medido, 2026-11-24)

**Síntoma:** DreamShaper XL Turbo (CPU) devolvía imágenes con aspecto de filtro (halos de colores de neón, colores quemados) y mala
anatomía. **Causa encontrada: el calendario de sigmas Karras con solo 4 pasos.** Con 4 pasos Karras llega a sigma 0,03 en el cuarto paso
(instantes 999, 687, 146, 0), y un modelo destilado para pocos pasos espera pasos repartidos de forma uniforme (999, 749, 499, 250):
`sgm_uniform` en stable-diffusion.cpp. **Arreglo:** `scheduler = "sgm_uniform"` en `ImageVariant.DSXL`; mismo tiempo por imagen.

Prueba (mismos prompt y semilla, 768 px, DPM++ 2M SDE; prompt «a woman waving at the camera in a park, full body, hands visible, photo»):

| ajustes | resultado |
|---|---|
| 4 pasos, **Karras**, guía 2, negativo largo de la app (lo de antes) | halos verdes y rosas, aspecto de filtro |
| 4 pasos, Karras, guía 2, sin negativo | los halos siguen, brazos con fantasma |
| 4 pasos, Karras, guía 1 | sin halos, pero borroso y con fantasmas |
| 8 pasos, Karras, guía 1 / guía 2 sin negativo / guía 2 con el negativo largo | limpio, manos de cinco dedos |
| 4 pasos, **sgm_uniform**, guía 2, con y sin negativo largo | limpio, manos de cinco dedos |

Lo que NO era la causa: **el negativo largo** (con 8 pasos funciona igual de bien con él) ni **el decodificador pequeño TAESDXL**
(frente al VAE completo: 30-33 dB, mismo brillo y saturación; solo pierde algo de detalle fino).

Límites de la prueba: una sola frase y una sola semilla; pesos fp32 de diffusers y mi propio muestreador (DPM++ 2M SDE de
k-diffusion, punto medio), no el GGUF Q8_0 ni el motor del móvil, así que **hay que confirmarlo en el teléfono**; las manos siguen
siendo el punto débil de SDXL a 768 px. Nada de esto está medido con otros prompts. El motor NPU XL usa también Karras con 4 pasos
(las imágenes de prueba de `docs/npu-sdxl.md` muestran los mismos halos); cambiarlo exige comprobar el cuantizado (se calibró con los instantes
de Karras) y queda pendiente. RealVisXL Lightning: ver la parrilla de abajo (también cambiado a `sgm_uniform`).

**¿Hay versiones más nuevas?** En Hugging Face, lo más reciente de Lykon en SDXL es de principios de 2024: `dreamshaper-xl-v2-turbo`
(feb 2024; el mismo repositorio trae también `v2_1` y una variante SFW) y `dreamshaper-xl-lightning` (mar 2024, un modelo distinto
pensado para 4 pasos). No se encontró nada posterior. Solo hay GGUF de la v2 Turbo (la de la app) y una conversión de la comunidad de
Lightning; la v2.1 solo existe como copias sin GGUF. Para personas y caras, la app ya ofrece RealVisXL Lightning.

Probado con la misma prueba (fp32, 4 pasos, `sgm_uniform`, guía 2, negativo largo): DreamShaper XL Lightning también da una imagen limpia, con manos de
cinco dedos, y en esta muestra algo más nítida que la Turbo; una sola muestra no basta para decir que sea mejor. Probarlo en la app exigiría un
GGUF (solo hay una conversión de la comunidad, `Solictous/dreamshaper-xl-lightning-GGUF`, sin revisar).

### Parrilla de ajustes con 4 prompts (misma semilla 11, fp32, 768 px salvo la última fila)

Prompts: mujer saludando en un parque, dos amigas riendo en una cafetería, guitarrista en la calle, retrato de un anciano
(`tools/npu_finetune/prompts_anatomy.txt`); negativo largo de la app; script `tools/npu_finetune/sdxl_schedule_matrix.py`.
Juzgado a ojo sobre las hojas de contacto (no hay métrica de «naturalidad»; los píxeles «neón» y la saturación solo confirman los halos).

**DreamShaper XL Turbo**

| ajustes | píxeles neón | saturación media | s/image (este equipo) | aspecto |
|---|---|---|---|---|
| 4 pasos, Karras, guía 2 (antes) | 0,12 % | 0,282 | 74 | halos, caras emborronadas, aspecto de filtro en los 4 prompts |
| 4 pasos, sgm_uniform, guía 2 | 0,00 % | 0,288 | 70 | natural; manos aceptables |
| **6 pasos, sgm_uniform, guía 2 (nuevo por defecto)** | 0,00 % | 0,326 | 99 | natural; dedos algo más nítidos (saludo, guitarra) |
| 8 pasos, sgm_uniform, guía 2 | 0,01 % | 0,336 | 141 | natural, parecido a 6 pasos |
| 4 pasos, sgm_uniform, guía 1,5 | 0,00 % | 0,269 | 75 | natural, algo más apagado; sin ventaja clara sobre 2 |
| 4 pasos, sgm_uniform, guía 2, **1024 px** | 0,00 % | 0,280 | 130 | la mejor composición (cuerpo entero, manos), pero casi el doble de tiempo y memoria |

**RealVisXL V5.0 Lightning** (5 pasos)

| ajustes | píxeles neón | saturación media | s/image | aspecto |
|---|---|---|---|---|
| Karras, guía 1,5 (antes) | 0,00 % | 0,332 | 93 | flecos de color, cara sobreafilada, barba como de plástico |
| **sgm_uniform, guía 1,5 (nuevo por defecto)** | 0,00 % | 0,300 | 91 | natural |
| sgm_uniform, guía 1 | 0,00 % | 0,262 | 43 | natural y la mitad de tiempo, pero obedece peor al prompt (ropa y banco raros) |

**Qué cambia por defecto:** DreamShaper XL pasa a 6 pasos con `sgm_uniform` (rango de `--steps` 2..10); RealVisXL pasa a `sgm_uniform`
(5 pasos, guía 1,5; rango 2..10). 768 px se mantiene: 1024 px mejora la composición pero duplica el tiempo y la memoria del móvil.
**Anatomía:** con estos ajustes no vi caras deformadas ni miembros de más en las 4 imágenes de cada configuración, pero las manos siguen
siendo irregulares (dedos fundidos o de más en algún plano) y 4 prompts no son una estadística.

**Sin cambios, y por qué:** los modelos NPU SD 1.5/2.1 usan Karras con 28-40 pasos, donde es el calendario habitual y limpio;
Z-Image usa su propio calendario de flujo. **NPU XL** pasa también al calendario uniforme (por defecto 6 pasos, hasta 16): se recalibró el cuantizado con esos instantes y el error en el
simulador es el mismo que antes (0,10 / 0,28 / 0,84 / 1,05 % en t = 999/749/499/249; `docs/npu-sdxl.md`, sección v4). Los binarios v73 están
compilados; v75/v79/v81 y la subida a Hugging Face están pendientes, y hasta entonces los zips publicados son los antiguos (calibrados para Karras).

Límites: pesos fp32 de diffusers y mi muestreador, no el GGUF Q8_0 ni el motor del móvil; una sola semilla; **no probado en el teléfono**.

### Comparación de calendarios y muestreadores en fp32 (2026-11-26)

Tres prompts (mujer pelirroja en un bosque, dos amigas en una cafetería, guitarrista en la calle), misma semilla, DreamShaper XL fp32, 768 px, 6 pasos,
guía 2. «Nitidez» = varianza del laplaciano (medida tosca: también cuenta el ruido).

| calendario + muestreador | nitidez (mujer / amigas / guitarrista) | aspecto |
|---|---|---|
| Karras + DPM++ SDE | 253 / 438 / 494 | muy contrastado, tipo HDR; con 4 pasos (el valor por defecto de `main` para NPU XL) sale pintado, borroso, con halos y ojos raros |
| **uniforme + DPM++ SDE** | 142 / 200 / 250 | natural, rostros limpios (el elegido) |
| uniforme + Euler Ancestral | 104 / 218 / 284 | casi igual de limpio; cambia la composición, sin ventaja clara |
| AYS + Euler Ancestral | 54 / 117 / 121 | el más oscuro y blando, poco detalle |
| AYS + DPM++ SDE | 64 / 138 / 160 | igual de blando |

AYS (NVIDIA) solo publica sus valores de SDXL para 10 pasos; aquí se interpolaron en log-sigma para 6 (como hace ComfyUI), así que no es su calendario oficial de 6 pasos.
Conclusión: se mantiene **uniforme + DPM++ 2M SDE**. Límites: tres prompts, una semilla, solo fp32 (no el NPU).
Sobre el síntoma «humanos pintados / baja resolución» en NPU XL: `main` todavía maneja el NPU con Karras (4 pasos por defecto); la corrección está en la rama (calendario
uniforme, 6 pasos, binarios v4 calibrados para él). Scripts: `sdxl_schedule_matrix.py` (config `nombre=calendario,pasos,guía,res[,muestreador]`).

### Votación a ciegas: AYS contra uniforme (2026-11-27)

Seis prompts (mujer saludando, amigas en una cafetería, guitarrista, retrato de anciano, abrazo, futbolista), una semilla, fp32, 768 px, 6 pasos, tres ajustes con letras
mezcladas y todo con `--x4` (Real-ESRGAN x4v3 y media a x2, 1536 px; `esrgan_x4_cpu.py`). Voto del usuario, a ojo, atendiendo a enfoque y caras:

| prompt | elegido | ajuste |
|---|---|---|
| saludo | B | AYS + Euler Ancestral |
| cafetería | A | AYS + DPM++ SDE |
| guitarrista | B (A y C estropean la cara; colores algo blandos) | AYS + Euler Ancestral |
| retrato | A, luego B | AYS + DPM++ SDE, luego uniforme + DPM++ |
| abrazo | ninguno (anatomía mal en los tres) | – |
| futbolista | C (la cara sigue algo mal) | uniforme + DPM++ |

Ronda previa (3 imágenes, abierta): guitarrista 4 (AYS + Euler), mujer 2 o 5 (uniforme + DPM++ o AYS + DPM++), amigas 5 (AYS + DPM++).
En total AYS gana o empata en 6 de 8 votos; los dos muestreadores se reparten los votos, así que se elige **AYS + DPM++ SDE** (el muestreador ya verificado del motor).
La medida de nitidez por laplaciano (toda la imagen) puntuaba mal a AYS por el fondo desenfocado y no coincide con lo que se ve en las caras: se descarta para esta decisión.
Límites: pocas imágenes, una semilla, criterio personal de una persona; AYS a 6 pasos es una interpolación mía de la tabla de 10 pasos de NVIDIA.
