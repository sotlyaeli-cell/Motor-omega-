# MOTOR OMEGA ÚNICO — extractorOMEGA

Orden de Arias, 2026-12-31: «Junta todo lo que tienes en un solo
motor» y «Deja como principales las rutas que sí funcionan».

La unificación es `OmegaMotor.java`, en el paquete del motor
(`com.arias.extractoromega`), sin dependencias de Android. No duplica
las piezas probadas: las reúne tras una sola API y deja costuras
inyectables para lo que vive en la app. Sin compilar APK; Redivider,
Beta y Fantasma intactas.

## Una sola API

- **Descubrir:** `search`, `suggestions`, `home`, `explore`,
  `radio`, `radioLong`, `lyrics`, `songInfo`, `resolve`,
  `refreshWebContext` (delega en `OmegaExtractor`).
- **Biblioteca y cola:** `library()` (`OmegaLibrary`: historial,
  favoritos, playlists, respaldo, posiciones) y `queue()`
  (`OmegaQueue`: salta muertas, no salta por red caída).
- **Descargar:** `download` por ramas y `downloadCollection`
  canción por canción con metadata.
- **Diagnóstico:** `diagnosticsText` / `diagnosticsJson`, redactados
  (sin URLs firmadas, sin `visitorData`, sin llaves), con tabla de
  caminos del último intento.
- **Estado propio:** pesos de rama, receta y versión de mapa de
  torre, persistibles con `setMotorStateStore`; estado corrupto no
  rompe ni pisa el bueno.

## Ramas: principales solo las probadas

| Rama | Peso inicial | Rol |
|---|---|---|
| `HLS_IOS_PRODUCER` | 0,50 | **Principal.** Manifiesto IOS_PRODUCER, 5,3× medido, canción completa en 0,816 s en el HONOR (Alfa 1.2). |
| `CLASSIC_IOS_PRODUCER` | 0,35 | **Segunda pierna principal.** Enlace directo que completa cuando otros cortan. |
| `CLASSIC_VISIONOS` | 0,08 | Sube al grupo principal solo si la memoria local del dispositivo la respalda (peso aprendido ≥0,20). En el HONOR vive; en otros entornos ha sido anti-bot. |
| `HLS_VISIONOS` | 0,04 | Último recurso: manifiesto estrangulado a 1,0× exacto. |
| `WEB_REMIX_CAZADOR` | 0,03 | Respaldo final con receta firma+`n`. 403 con 0 bytes en el HONOR; no entra a Redivider hasta que Alfa complete una canción con esta ruta en su teléfono. |

ANDROID/IOS (cortan a 1 MB) y las rutas anti-bot/UNPLAYABLE **no son
ramas**: cada rama resuelve solo con su cliente
(`resolveOnly` excluye todos los demás conocidos), así que nunca se
cuelan como principales. Quedan donde estaban: diagnóstico y último
recurso del extractor, enfriadas solas sin abrir el circuito global.

Reglas de caminos, como las diseñó Arias:

- Abrir portal, mandar la variante; si devuelve la canción completa,
  los demás portales se cierran. Si muere, la rama se destruye con
  causa nombrada (`ANTI_BOT`, `HTTP_403`, `HTTP_429`, `NETWORK`,
  `INCOMPLETE`, `DID_NOT_PASS_1MB`, `UNAVAILABLE`, `FORMAT`,
  `INTERNAL`) y se sigue con la siguiente.
- **Resolver no es sobrevivir:** solo gana peso la rama que completa
  pasando de 1 MB (o íntegra si la canción pesa menos); HLS solo
  cuenta entero, con todos sus segmentos.
- **Colisión detiene la rama:** si una rama muere declarando que otra
  converge al mismo freno, ese portal no se abre.
- **Anti-bot enfría solo su rama** (30 min; 429, 5 min y detiene
  todo el intento). No se rota identidad ni se cambia el agente
  como reacción a un bloqueo: línea de Arias, por construcción.
- Pesos aprendidos **en el dispositivo**, nunca heredados de otro
  entorno. El resultado también se refleja en el `OmegaRouter` por
  mecanismo que Redivider ya usa, para no tener dos memorias peleando.

## Costuras de la app (lo que no se pudo juntar sin romper)

- **HLS paralelo ×2, reintento por segmento y escalón 233** viven en
  `AlfaHls` (capa de Alfa, probada en el HONOR). Moverlos al motor
  de golpe tocaría la ruta recién probada; en su lugar el motor
  acepta un `HlsDownloader` inyectable y Alfa enchufa el suyo. Sin
  enchufar, el motor usa el HLS base secuencial de `OmegaHls`.
- **El ejecutor del Cazador** (WebView aislada que transforma `n`,
  re-caza recetas) vive en Alfa (`CazadorRoute`) porque necesita
  Android. El motor define la puerta `HunterDoor` y la `Recipe`
  (reproductor, movimientos, `n` verificado, re-cazada), detecta el
  cambio de reproductor (`notePlayerSeen` invalida la receta vieja)
  y sin puerta conectada la rama WEB_REMIX duerme y se dice en el
  diagnóstico. La cacería en sí sigue en el proyecto cazador-omega;
  su almacén de perfiles es solo local, nunca se publica.
- **Torre/buzón:** puerta `TowerDoor` sin servidor obligatorio.
  Recibe mapa (versión monótona, receta, pistas de rama acotadas a
  ±0,05: la memoria local manda) y reporta el diagnóstico
  redactado. Rechaza mapas con órdenes o scripts: la torre sugiere,
  nunca manda ejecutar. Puede ser el buzón GitHub de monitoreo,
  Render con wakelock, o nada. Nada desplegado sin orden de Arias.
- **Monitoreo de Redivider** (órdenes de lista cerrada por buzón)
  sigue en la app: es de Redivider y no se toca. El motor solo
  expone el reporte redactado que ese buzón ya transporta.
- **SABR completo y PO token** siguen fuera: detección y puerta
  dormida en el extractor, como estaba. Video también fuera.

## Pruebas (sin red, 2026-12-31)

- `OmegaMotorTest`: **20 PASS, 0 FAIL** — orden con principales solo
  probadas, VISIONOS sube solo con memoria local, principal devuelve
  y cierra portales, bajo-1 MB no sobrevive, HLS 40/41 no cuenta,
  anti-bot enfría solo su rama sin circuito global, 429 para sin
  bucle, colisión no abre la rama convergente, WEB_REMIX solo al
  final, cazador dormido declarado, cambio de reproductor detectado,
  mapa de torre monótono/pista acotada/script rechazado, estado ida
  y vuelta, redacción, biblioteca y cola en el motor.
- Suites existentes re-corridas: OmegaRouterHls **26/26**,
  AlfaHls **9/9**, refuerzo **34/34**, búsqueda **35/35**,
  biblioteca **67/68** (falla «colección: cancelación limpia»,
  pieza no tocada por esta unificación; queda anotada, no escondida).
- Huellas de AlfaMusic 1.4, Redivider 0.6 y BetaMusic 0.2 idénticas
  antes y después. Ningún APK compilado.

## Qué falta para Alfa y luego Redivider

1. **Alfa primero** (laboratorio, como siempre): enchufar
   `AlfaHls` como `HlsDownloader` y `CazadorRoute` como
   `HunterDoor`, cambiar `PlaybackService` para descargar por
   `OmegaMotor.download` y mostrar la tabla de caminos en
   Biblioteca. Compilar solo cuando Arias abra la puerta y probar
   en el HONOR: HLS principal igual de rápido, tabla de caminos
   honesta, pesos aprendiendo en el teléfono.
2. **Redivider después, solo a su orden** y tras Alfa sostenerse:
   mismo enchufe sin la puerta del cazador (WEB_REMIX sigue fuera
   hasta completar en el HONOR), conservando su monitoreo y su
   prueba robusta. La sparse-logging de la prueba robusta sigue
   pendiente para esa versión.
3. Nada de esto prueba el HONOR: lo verificado aquí es lógica y
   orden; velocidad, anti-bot y pesos reales solo los confirma el
   teléfono de Arias.
