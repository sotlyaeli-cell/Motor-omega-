# MECHANISMS.md — extractorOMEGA

Mapa de mecanismos de entrega con datos reales probados, escrito el
2026-12-31. Cada afirmación sale del código de este proyecto, de los
partes del Cazador/Científico OMEGA o de diagnósticos pegados desde el
HONOR de Arias. Lo no verificado se marca como tal.

La frase que resume todo: **HLS es el camino fuerte, no el respaldo.**
CLASSIC respalda, el manifiesto de VISIONOS es último recurso marcado
y WEB_REMIX con receta es respaldo final.

## Mapa de mecanismos

| Mecanismo | Rol | Origen | Velocidad medida | Prioridad |
|---|---|---|---|---|
| HLS | Principal | Manifiesto de IOS_PRODUCER | 5,3× tiempo real secuencial; canción completa en 0,816 s en el HONOR | 1 |
| CLASSIC | Respaldo | Enlace directo de un solo archivo | Completa por VISIONOS/IOS_PRODUCER; ANDROID/IOS cortan a 1 MB | 2 |
| HLS | Último recurso marcado | Manifiesto de VISIONOS | 1,0× tiempo real exacto, estrangulado | 3 |
| WEB_REMIX con receta | Respaldo final | Reproductor web, firma + `n` del Cazador | 403 con 0 bytes en el HONOR | 4 |

El orden de arriba es el que ejecuta AlfaMusic desde la 1.2
(`PlaybackService`): HLS principal con manifiesto de IOS_PRODUCER,
clásica de respaldo, manifiesto de VISIONOS solo como último recurso
y WEB_REMIX del cazador al final. En el motor compartido
(`OmegaExtractor.downloadAudio`, el camino de Redivider) el orden lo
decide el router por salud entre CLASSIC y HLS, con el otro de
respaldo si el elegido corta o trunca.

## HLS (principal)

Dos capas que coexisten, no dos implementaciones rivales:

- **`OmegaHls` (motor)**: parser propio y descarga base. Parsea el
  manifiesto maestro (`EXT-X-MEDIA`, `EXT-X-STREAM-INF`) y la lista
  de segmentos (`EXTINF`, `EXT-X-MAP`, `EXT-X-ENDLIST`), elige
  rendición de audio puro (234 en calidad, 233 en ahorro; sin audio
  puro devuelve null, no finge con una muxada), cose los segmentos en
  orden validando cada uno y la integridad total, y reanuda por
  segmento con `.part` + `.hlsmeta`. Cancelable entre segmentos. Un
  403/429 se reporta tal cual y para: no salta anti-bot.
- **`AlfaHls` (capa de Alfa)**: usa los parsers de `OmegaHls` y añade
  lo medido por el Científico: segmentos en **paralelo ×2** (precarga
  el siguiente mientras escribe el actual) con caída a secuencial si
  la red se atasca, **reintento por segmento** sin reiniciar la
  canción, **arranque con el primer segmento** (el progreso avisa
  desde el segmento 1) y **calidad baja 233 como escalón de
  emergencia** cuando la alta se atasca dos veces seguidas. Vive en
  la capa de Alfa para no tocar Redivider.

### El origen del manifiesto es la variable que más pesa

Medido por el Científico el 2026-12-30, misma canción (213 s, 38
segmentos), parte en
`cazador-omega/partes/parte-cientifico-hls-20261230.md`:

| Rama | Completa | Tiempo | Velocidad |
|---|---|---|---|
| Alta 234 secuencial, manifiesto IOS_PRODUCER | 38/38 | 40,0 s | 696 kbps (5,3× tiempo real) |
| Baja 233 secuencial, manifiesto IOS_PRODUCER | 38/38 | 36,1 s | 291 kbps (5,9×) |
| Alta 234 paralelo ×2 | 38/38 | 19,9 s | 1.399 kbps (10,7×) |
| Alta 234 paralelo ×4 | 38/38 | 12,8 s | 2.173 kbps (16,6×) |
| Alta 234, manifiesto VISIONOS | 38/38 | 211,5 s | 131 kbps (1,0× exacto) |

El mismo audio desde IOS_PRODUCER baja a 5,3× tiempo real; desde
VISIONOS baja estrangulado a 1,0× exacto, sin colchón: cualquier
bache de red ahí es atasco. Por eso el manifiesto se pide siempre a
IOS_PRODUCER (`OmegaExtractor.resolveHlsManifest` solo acepta ese
cliente) y el de VISIONOS entra solo como último recurso, marcado en
el diagnóstico como tal. No son respaldos equivalentes.

Confirmado en el HONOR de Arias el 2026-12-30 con AlfaMusic 1.2
(diagnóstico pegado por él): HLS principal, manifiesto IOS_PRODUCER,
itag 234 en paralelo ×2, **41/41 segmentos, 0 atascos, 0 reintentos,
3.332 KB en 0,816 s** en su Wi-Fi. Es el mejor camino medido en su
teléfono y su red.

Datos de diseño que salieron de esa medición:

- Paralelo ×2 es el punto dulce; ×4 solo con red demostrada (en red
  floja compite consigo mismo). No se usa ×4 por defecto.
- La baja 233 pesa 1,31 MB contra 3,48 MB de la alta y su ventaja es
  el umbral: necesita ~49 kbps sostenidos contra ~130 kbps de la
  alta. Es escalón de emergencia, no calidad por defecto.
- Esperar 1 segmento cubre ~5 s de audio y suena en ~1,4 s en el
  entorno de medición; el colchón se construye solo mientras suena.
- Playlist en vivo (sin `EXT-X-ENDLIST`) se rechaza para descarga y
  se reproduce como manifiesto; segmento vacío cuenta como atasco.

## CLASSIC (respaldo)

Enlace directo de un solo archivo, sin downloader separado con nombre
propio: baja por `OmegaDownloader`, con petición por rangos,
reanudación desde `.part` (solo si consta que es del mismo archivo
remoto), cancelación limpia entre trozos y validación de integridad
contra el tamaño esperado (`OmegaRouter.validateIntegrity`: cuadra
entre 98 % y 102 %; sin esperado no finge; de más tampoco pasa).

Rutas que lo alimentan: VISIONOS e IOS_PRODUCER completan; ANDROID e
IOS resuelven pero cortan a 1 MB (HTTP 403 en el byte 1.000.000,
probado el 2026-12-29 que no es la firma ni el parámetro `n`), así
que no entran al router como mecanismo completo. En Alfa la clásica
solo entra si HLS principal no completa.

## WEB_REMIX con receta (respaldo final)

Ruta web con firma y parámetro `n` descifradas por el Cazador OMEGA
(`CazadorRoute`, WEB_REMIX con identidad móvil; MWEB puro solo
entrega SABR). La resolución funciona y entrega formatos firmados,
pero la descarga muere con **403 al empezar, 0 bytes, en el HONOR de
Arias**, incluso con enlace fresco y en ambas identidades probadas
(escritorio y móvil, Alfa 0.6–1.1). En el entorno de Tarek la misma
ruta completa a velocidad plena en unos videos y da 403 en otros con
la receta recién cazada y verificada: apunta a video, momento y
salida de red o token de confianza, no a la receta. Sigue abierto.

Limitaciones, para no invertir donde no toca:

- Es respaldo final: solo se intenta si HLS y CLASSIC no completaron.
- **Compuerta vigente de Arias: no entra a Redivider** hasta que Alfa
  complete una canción con esta ruta en su HONOR, con el cazador
  activo vigilando cambios del reproductor.
- La receta caduca: YouTube cambió el reproductor el 2026-12-30
  (e03ac44d → 4c4e7363, receta de 5 a 9 movimientos) y el cazador lo
  detectó, re-cazó y verificó el mismo día. Sin cazador activo, esta
  ruta se pudre sola.
- El token de confianza anti-robot es el frente pesado no abierto.
  No se rota identidad para evadir anti-bot: es línea de Arias.

## Router (OMEGA ROUTER)

Selector adaptativo entre CLASSIC y HLS (`OmegaRouter`, 2026-12-29).
No es una ruleta para esconder una ruta: elige el mecanismo saludable
que hoy entrega completo, deja descansar el que falla y aprende en el
dispositivo.

- Pesos iniciales **60/40** (CLASSIC/HLS), que aprenden con cada
  entrega y se persisten en el estado del extractor (estado viejo sin
  router o corrupto no rompe: pesos por defecto, probado en tests).
- Salud = disponibilidad, integridad de la entrega (truncada cuenta
  como fallo aunque baje rápido), latencia reciente (una entrega
  íntegra pero >3× la mediana histórica pierde peso: velocidad
  puntual no es salud), errores consecutivos y compatibilidad.
- **Cortacircuitos independiente por mecanismo**: 3 fallos seguidos
  enfrían solo ese mecanismo 5 minutos, nunca el otro. Ante
  anti-bot/429 se enfría y se avisa; no se busca otra identidad.
- **Anti-bot de rutas extra no abre el circuito global**: solo 3
  anti-bot seguidos de rutas buenas (VISIONOS, IOS_PRODUCER, ANDROID,
  IOS) o un 429 real lo abren. Las rutas extra se enfrían solas y no
  bloquean a las buenas.
- Dato real de aprendizaje: en Redivider 0.6, tras la prueba robusta
  del 2026-12-30 (21 min 49 s, 0 cortes), el router había aprendido
  solo **HLS peso 0,71 contra CLASSIC 0,29**, lo mismo que Arias
  sintió en el teléfono. En Alfa el orden de arranque es fijo (HLS
  manda) y el router registra cada entrega para aprender igual.

### ¿El router aprende por origen o solo por mecanismo?

**Solo por mecanismo.** Verificado en el código el 2026-12-31:
`OmegaRouter` guarda exactamente dos estados de salud, CLASSIC y HLS,
y sus registros (`recordSuccess`, `recordFailure`,
`recordBotBlocked`) reciben mecanismo, latencia e integridad, sin
origen. El origen del manifiesto hoy es **política fija**, no
aprendizaje: en Alfa lo decide el orden de `PlaybackService`
(IOS_PRODUCER primero, VISIONOS último recurso marcado) y en el motor
`resolveHlsManifest` solo pide a IOS_PRODUCER. El origen sí se guarda
como dato de diagnóstico (`AlfaHls.manifestOrigin`, visible en
Biblioteca), pero no pesa en ninguna decisión del router.

Consecuencia práctica: una entrega HLS lenta desde manifiesto
VISIONOS (1,0×) castigaría el peso de HLS entero, incluido el
manifiesto bueno de IOS_PRODUCER, porque el router no distingue
origen. Hoy eso casi no pasa porque el manifiesto de VISIONOS apenas
se usa, pero es el hueco real.

**Próximo refuerzo propuesto, no aplicado:** que el router aprenda
por mecanismo + origen (HLS/IOS_PRODUCER, HLS/VISIONOS, CLASSIC),
para que lo estrangulado no castigue a lo bueno. Queda como propuesta
para cuando Arias lo ordene; no está en el código.

## Lo que falta verificar bajo estrés

Lista honesta: lo funcional está probado en tests sin red (AlfaHls
9/9 y OmegaRouterHls 26/26 al 2026-12-31) y en el HONOR en uso real,
pero esto no se ha medido:

- [ ] Paralelo ×2 en red floja real y con la casa usando el Wi-Fi:
  ¿satura o se sostiene? (×4 ni se ha probado en el teléfono.)
- [ ] Reintento por segmento con fallos repetidos: hoy reintenta una
  vez por segmento y cae a secuencial, sin espera creciente entre
  reintentos. ¿Alcanza con 10 % de segmentos fallando?
- [ ] `.part` de otra canción o truncado a mitad de segmento en HLS:
  el motor reanuda por segmento si el `.hlsmeta` cuadra; Alfa borra
  el `.part` y empieza de cero. Sin test de corrupción cruzada.
- [ ] Integridad sin tamaño esperado: hoy no finge y acepta si los
  segmentos completaron. Sin medir qué pasa si el manifiesto miente.
- [ ] Escalón a 233 en red floja real del HONOR: medido el umbral en
  el entorno de Tarek, sin confirmar que rescate en su red.
- [ ] Enlace o manifiesto que expira a mitad de descarga larga.
- [ ] Router por origen (propuesta de arriba, sin aplicar).
- [ ] WEB_REMIX completando en el HONOR: es la compuerta para que
  entre a Redivider y sigue sin cumplirse. Pruebas pendientes sin
  compilar: auto-prueba en Biblioteca y misma canción con datos
  móviles y Wi-Fi apagado, para separar red de casa contra token.
- [ ] Separar descarga pura de política de escalón en `AlfaHls` y
  migrar tests a JUnit 5: propuesta anotada, sin refactor sobre la
  ruta recién probada.
- [ ] Idempotencia si el destino ya existe completo: rechazada a
  propósito; sin metadatos de integridad podría servir una canción
  truncada. La reanudación por segmento ya vive en el motor.

## Fuentes

- Código: `OmegaHls.java`, `AlfaHls.java`, `OmegaRouter.java`,
  `OmegaExtractor.java`, `OmegaDownloader.java`, `PlaybackService.java`
  y `CazadorRoute.java` en este proyecto.
- Medición HLS: `cazador-omega/partes/parte-cientifico-hls-20261230.md`
  y `hls-variables-20261230.json` (2026-12-30).
- HONOR de Arias: diagnóstico Alfa 1.2 del 2026-12-30 (41/41
  segmentos, 0,816 s) y prueba robusta Redivider 0.6 del 2026-12-30
  (21 min 49 s, 0 cortes, HLS 0,71 contra CLASSIC 0,29).
- Corte de 1 MB y rutas: diagnósticos del 2026-12-29 en BetaMusic y
  Redivider 0.4.

## Motor único (2026-12-31)

A orden de Arias («Junta todo lo que tienes en un solo motor» y
«Deja como principales las rutas que sí funcionan»), todo quedó
reunido tras una sola API en `OmegaMotor.java` (paquete del motor,
sin Android, sin compilar APK, Redivider/Beta/Fantasma intactas).
Documento completo: `MOTOR-UNICO.md`.

- Principales solo las probadas completando: `HLS_IOS_PRODUCER`
  (peso inicial 0,50) y `CLASSIC_IOS_PRODUCER` (0,35).
  `CLASSIC_VISIONOS` (0,08) sube solo con memoria local del
  dispositivo; `HLS_VISIONOS` (0,04) último recurso;
  `WEB_REMIX_CAZADOR` (0,03) respaldo final. ANDROID/IOS y las
  anti-bot/UNPLAYABLE no son ramas y no se cuelan: cada rama
  resuelve solo con su cliente.
- Caminos: rama que devuelve cierra los demás portales; rama que
  muere se destruye con causa nombrada; colisión no abre la rama
  convergente; anti-bot enfría solo su rama sin circuito global;
  429 detiene el intento. Solo cuenta completar pasando de 1 MB,
  HLS entero.
- Costuras: `HlsDownloader` para el HLS paralelo de Alfa,
  `HunterDoor` para el ejecutor del Cazador en la app,
  `TowerDoor` para torre/buzón sin servidor obligatorio (mapa
  monótono, pistas acotadas, órdenes/scripts rechazados).
- Pruebas sin red: OmegaMotorTest 20/20; router/HLS 26/26,
  AlfaHls 9/9, refuerzo 34/34, búsqueda 35/35, biblioteca 67/68
  (cancelación de colección, pieza no tocada). Falta enchufarlo en
  Alfa y probarlo en el HONOR; Redivider solo a orden de Arias.
