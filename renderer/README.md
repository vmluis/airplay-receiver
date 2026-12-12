# `:renderer` — Renderizador OpenGL ES del vídeo AirPlay

Módulo Android (Kotlin, sin Compose) que muestra los frames decodificados por el módulo `:video`
en un `SurfaceView`, aplicando en tiempo real la configuración de imagen de `:imageprocessing`.

## Arquitectura

```
MediaCodec (:video)
      │  Surface(textura externa)                    ┌──────────────────────────────┐
      ▼                                              │  hilo de render dedicado     │
SurfaceTexture  ──onFrameAvailable──►  señal atómica │  EGL14 · GLES20 (ES2)        │
 (GL_TEXTURE_EXTERNAL_OES)                           │  SurfaceTexture.updateTexImage│
      │  getTransformMatrix()                        │  ImageTransform.compute()    │
      ▼                                              │  1 draw call + swapBuffers   │
 Shader de color (brillo/contraste/saturación/nitidez)└──────────────────────────────┘
      │
      ▼
 SurfaceView (pantalla completa, fondo negro en barras)
```

- **Hilo de render propio** (`AirPlay-Render`) con **Looper propio**: crea EGL (config RGBA8888,
  contexto ES2, con fallback ES3 y config RGB888/relajada), la textura externa, el
  `SurfaceTexture` y **tres programas GL precompilados** (ver abajo). Corre con prioridad
  `THREAD_PRIORITY_URGENT_DISPLAY` y nunca toca el hilo principal.
- **Frame pacing (medido en el Chromecast HD)**: el hilo de render tiene Looper propio y soporta
  varias estrategias ([RenderPacingMode]); la **por defecto es el pacing por vsync con swap
  bloqueante** (`LEGACY_BLOCKING`: render inmediato en cada `onFrameAvailable`, `eglSwapBuffers`
  con swap interval 1), la única que midió ~59,9 fps, 0 late frames y 100 % smoothness en 3
  repeticiones. Las variantes con callback de Choreographer (cadena continua, one-shot, eager
  acquire) están implementadas y medidas: **drenar la SurfaceTexture sólo en el vsync hace que el
  decoder H.264 Amlogic descarte frames** (su cola de salida se llena en ráfagas) y bajaba a
  47–57 fps aunque el decoder reportase 60 fps; además `drawMs` deja de incluir el bloqueo de vsync
  (0,9–1,2 ms) pero la cadencia empeora. Se conservan como alternativas documentadas para otros
  dispositivos y `setFramePacing(false)` expone el modo de baja latencia
  (`IMMEDIATE_NON_BLOCKING`: render inmediato + swap interval 0). Cuando no hay frames el hilo
  duerme en su Looper (cero polling). Además hay un reloj de vsync ligero (callback de Choreographer
  que sólo apunta los timestamps de vsync) que permite estimar el instante real de presentación y
  medir la fluidez sobre la rejilla de vsync en lugar de sobre el instante de swap.
- **Drenaje completo de la cola**: `onFrameAvailable` del `SurfaceTexture` puede coalescer avisos
  cuando ya hay varios buffers encolados; cada pasada de render llama a `updateTexImage()` en bucle
  hasta que `getTimestamp()` deja de cambiar (una llamada con la cola vacía es un no-op). Así nunca
  se deja el último frame atascado ni se hace back-pressure sobre MediaCodec.
- **Sin allocations ni logs por frame** en el hilo de render: geometría cacheada, quad estático en
  un VBO (atributos y punteros fijados una sola vez), matriz de textura reutilizada, contadores
  atómicos. La única asignación periódica (una cada ~1 s) se hace en el hilo de estadísticas.
- **Ruta de dibujo optimizada (fase 2)**:
  - tres programas: `copy` (una sola muestra, sin color math; caso por defecto), `color`
    (brillo/contraste/saturación) y `sharp` (color + unsharp). Con `sharpness=0` el shader no
    contiene ninguna de las 4 muestras ni los 4 `mat4×vec4` del unsharp; con el resto de ajustes
    por defecto (`copy`) el frame es un único `texture2D`;
  - el unsharp usa dos deltas de texel **premultiplicados por la matriz del SurfaceTexture en CPU**
    (la transformación es afín), así el fragment shader sólo suma coordenadas;
  - se omite `glClear` de pantalla completa cuando el quad cubre todo el surface (escribe todos los
    píxeles con alfa 1), y sólo se hace cuando hay barras (letterbox/pillarbox);
  - blend/dither/depth/stencil, `glClearColor`, textura, `glViewport`, programa y uniforms se fijan
    una sola vez / sólo cuando cambian (valores cacheados).
- **Estadísticas/diagnóstico**: hilo `AirPlay-RenderStats`; listener de `RendererStats` ~1 Hz y una
  línea `Logs.i` cada 5 s (tag `AirPlayVideoView`) con FPS de render, frames presentados/consumidos/
  descartados, tamaño de vista y de fuente, geometría (viewport + uv + rotación/flip + `pixelExact`),
  intervalo medio y máximo de frames drenados por pasada, tiempos medios por pasada
  (drenaje/dibujo/swap), **latencia real decoder→present** (`pipelineLatencyMs`), **métricas de
  fluidez** (`expectedMs`, `jitterMs`, `lateFrames`, `smoothnessPct`, `coalescedWin`), modo de
  pacing activo y datos de GL/EGL.
- **Ciclo de vida robusto**: `surfaceCreated/Changed/Destroyed`, `onDetachedFromWindow` y `release()`
  destruyen EGL/SurfaceTexture/Surface en orden y sin fugas; si el renderer falla se avisa al
  decoder y se reintenta la creación del hilo de render (máx. 2 veces por superficie).

## API pública (estable, la consumen `:app` y `:video`)

```kotlin
package com.airplay.tv.renderer

data class RendererStats(
    val fps: Double,
    val renderedFrames: Long,
    val droppedFrames: Long,
    val lastFrameIntervalMs: Double,
    val pipelineLatencyMs: Double = 0.0,      // media 1 s de (nanoTime - SurfaceTexture.getTimestamp())
    val expectedFrameIntervalMs: Double = 0.0, // 16.666 para 60 fps (hint o media medida)
    val frameIntervalJitterMs: Double = 0.0,   // desviación típica de intervalos presentados (1 s)
    val lateFrames: Long = 0,                  // intervalos > 1.5x el esperado en la ventana
    val smoothnessPercent: Double = 100.0,     // 100*(1 - late/frames)
    val coalescedFrames: Long = 0,             // frames drenados y superados antes de presentar
)

class AirPlayVideoView(context: Context, attrs: AttributeSet? = null) : SurfaceView {
    fun setDecoderSurfaceListener(listener: ((Surface) -> Unit)?)
    fun setSurfaceTeardownListener(listener: (() -> Unit)?)
    fun updateImageConfig(config: ImageConfig)     // thread-safe, se aplica al siguiente frame
    fun setVideoSize(sourceWidth: Int, sourceHeight: Int) // tamaño del vídeo decodificado
    fun setVideoSize(sourceWidth: Int, sourceHeight: Int, fps: Float) // tamaño + fps de origen
    fun setFrameRateHint(fps: Float)               // fps de origen: hint de display + métricas
    fun setFramePacing(enabled: Boolean, matchDisplayFrameRate: Boolean = false)
    // enabled=true -> pacing por vsync (swap bloqueante, el mejor medido)
    // enabled=false -> render inmediato + swapInterval 0 (mínima latencia, sin pacing)
    // matchDisplayFrameRate=true -> pide al compositor cambiar al modo del FPS de origen
    //   (FIXED_SOURCE + CHANGE_FRAME_RATE_ALWAYS, API 30/31)
    fun setStatsListener(listener: ((RendererStats) -> Unit)?)
    fun release()
}
```

## Orden de integración recomendado

1. Añadir `AirPlayVideoView` al layout (o a un `FrameLayout`) y adjuntarlo a la ventana. Al
   crearse la superficie, el módulo inicializa EGL en su hilo de render.
2. Registrar el listener de superficie **antes o después** de que la surface exista (si se registra
   después, se entrega el `Surface` ya listo inmediatamente):
   ```kotlin
   view.setDecoderSurfaceListener { surface ->
       // configurar MediaCodec con este Surface (hilo principal)
   }
   view.setSurfaceTeardownListener {
       // parar/liberar MediaCodec: el Surface deja de ser válido
   }
   ```
3. En cuanto el decoder/SPS conozca el tamaño: `view.setVideoSize(width, height)`.
4. Con los ajustes de imagen de la pantalla "Imagen": `view.updateImageConfig(ImageConfig(...))`
   (desde cualquier hilo; se aplica al siguiente frame).
5. Estadísticas opcionales: `view.setStatsListener { stats -> runOnUiThread { panel.update(stats) } }`.
   El listener se invoca desde un hilo propio, nunca desde el hilo de render.
6. En `onDestroy`/al quitar la vista definitivamente: `view.release()`.

## Diagnóstico de stutter

Filtrar en logcat:

```bash
adb logcat -s AirPlay/AirPlayVideoView AirPlay/GlRenderThread AirPlay/EglCore
```

Cada 5 s aparece una línea del tipo:

```
render diag: renderFps=59.94 renderedFrames=... windowRendered=...
droppedFrames=... windowDropped=... consumedFrames=... windowConsumed=...
view=1920x1080 source=1920x1080 avgFrameMs=16.68 lastFrameMs=16.66
passes=300 drainMs=0.42 drawMs=1.85 swapMs=13.90 maxDrain=2 lastDrain=1
geometry=viewport=0,0 1920x1080 uv=(0.0,0.0,1.0,1.0) pixelExact=true
gl=[ES2 RGBA=8/8/8/8 depth=0 samples=0 ... renderer=Mali-G31 ...]
```

Interpretación rápida:

- `pixelExact=true` y `view == source` ⇒ el frame se pinta 1:1, sin escalado ni filtrado extra
  (`GL_LINEAR` con muestreo alineado a texel es exacto); si `pixelExact=false` revisar
  `ImageConfig.mode`/`aspectPreset`/`zoom`/`rotationDegrees`/flip antes de culpar al renderer.
- `pipelineLatencyMs` = media de la última ventana de 1 s de
  `(System.nanoTime() tras eglSwapBuffers − SurfaceTexture.getTimestamp()) / 1e6`: mide el camino
  decoder→entrega al compositor (incluye la cola del decoder, la espera al vsync de Choreographer y
  el render). `0.00` sólo hasta completar la primera ventana. Con frame pacing, la presentación
  visible ocurre en el vsync siguiente (pipeline estándar de un frame).
- `drawMs` con pacing por Choreographer ya **no** incluye el bloqueo de vsync: debe bajar a ~1-2 ms
  y ser estable; `swapMs` también pequeño. Si `drawMs` vuelve a ~13 ms es que el pacing está en modo
  legacy (swap interval 1): mirar `pacing=` en la línea.
- `expectedMs`/`jitterMs`/`lateFrames`/`smoothnessPct`: calidad del frame pacing medida sobre los
  **instantes estimados de presentación en vsync** (no sobre los instantes de swap, para no
  confundir el jitter de llegada con judder real). `lateFrames > 0` significa intervalos >1.5x el
  esperado (micro-stutter percibido); `coalescedWin` cuenta frames drenados que no se presentaron
  por llegar en ráfaga entre vsyncs.
- Segunda línea `pacing diag:` con la instrumentación de pacing: `mode`, `vsyncCb/s` (callbacks de
  Choreographer por segundo), `vsyncAvgMs`/`vsyncMaxMs`, `vsyncLate`/`vsyncVeryLate` (intervalos de
  callback >1,5x/>2,5x el nominal ⇒ vsyncs perdidos), `frameArrivals/s` (llegadas del decoder),
  `vsyncPosts/s`, `idleVsyncs`, `swapSlow` (swaps >8 ms) y `swapMaxMs`. Sirve para distinguir "no
  llegan frames" de "no llegan callbacks de vsync" o "el swap se bloquea".
- Si `expectedMs` no es el del origen, la app no llamó a `setFrameRateHint(fps)` (o al overload de
  `setVideoSize`): sin hint, el renderer deriva la expectativa de la primera ventana medida.
- `renderFps` muy por debajo de los frames que entrega el decoder + `windowDropped` > 0 ⇒ el
  renderer no llega (o el hilo de render se bloquea en `swapBuffers`); `maxDrain` alto indica
  ráfagas de frames (red/decoder).
- `consumedFrames` sube pero `renderedFrames` no ⇒ `updateTexImage`/swap fallando (ver warnings).
- `source` distinto del tamaño real del vídeo ⇒ revisar qué `setVideoSize` llama `:video`.
- `drainMs`/`drawMs` altos ⇒ coste del renderer (o cola de frames atrasada); `swapMs` ≈ 16 ms es
  normal (throttle de vsync), pero si `swapMs` es mucho mayor o muy irregular, el compositor/display
  está limitando y el cuello de botella no es el shader.

## Limitaciones conocidas

- Validado en hardware (Chromecast HD, Android 14, Mali-G31): mirroring 1080p real y emisor
  sintético con `pixelExact=true`, 0 frames descartados en la ruta de vídeo; la validación es en
  última instancia visual desde `:app` (`adb logcat`, captura).
- Sin gestión de HDR/colorimetría: el shader asume RGB no premultiplicado que entrega el decoder
  (SDR, BT.601/709 según decoder). El rango de color lo fija MediaCodec/gralloc, no este módulo.
- No se usa `eglPresentationTimeANDROID`; el pacing por defecto es el swap bloqueante (ver arriba)
  y las variantes Choreographer están medidas y documentadas como alternativas.
- La pista de frame-rate (`Surface.setFrameRate` con `FIXED_SOURCE` + `CHANGE_FRAME_RATE_ALWAYS`,
  API 30/31) **no consiguió cambiar el modo de pantalla en el Chromecast HD**: `dumpsys display`
  sigue en 59,94006 Hz aunque el TV anuncia un modo 1920x1080@60,000004 (id 11) y el log confirma la
  llamada correcta (`fps=60.000 compatibility=FIXED_SOURCE strategy=ALWAYS supportedHz=[...]`);
  el compositor creó un `frameRateOverride` para la app pero mantuvo el modo. Se deja la llamada
  implementada (no se fuerza nada más) y se documenta como limitación del compositor/TV; el modo de
  60,000 Hz queda pendiente de validar si el TV lo permite (ajuste "match content" del sistema).
- El decodificador Amlogic descarta frames si el consumidor drena la SurfaceTexture sólo en el
  vsync; por eso el pacing por callback de Choreographer no es el default.
- La nitidez (unsharp mask) añade 4 muestras de textura por píxel; desactivada por defecto
  (`sharpness = 0`) no tiene coste (programa `copy`). Con nitidez activa el coste GPU es mayor
  (4 fetches) pero ya sin `mat4×vec4` por vecino.
- La orientación del buffer/crop del decoder se sigue delegando en `getTransformMatrix()`; la
  rotación/espejo de usuario (`ImageConfig.rotationDegrees`/`flipHorizontal`/`flipVertical`) se
  hornea en el afín quad→textura de `ImageTransform` y no cuesta nada por frame.
- La rotación de usuario 90/270 se muestra con la relación de aspecto del frame ya rotado (letterbox
  en pantallas 16:9), que es el comportamiento esperado.
