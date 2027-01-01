# Sonavia

**La vía del sonido.**

Sonavia es una app Android de música con cara comercial e identidad propia, construida para probar en uso real el **motor OMEGA único** de Arias sin tocar las apps que ya funcionan. Nació el 31 de diciembre de 2026, cuando Arias eligió el nombre —**Sonavia**, de *sonido* + *vía*: la vía por donde el sonido sí llega— y ordenó: «Ok haz la app».

Su logo es una onda de sonido neón que se curva formando una **S** y una vía que cruza un portal de luz cian hacia el morado, sobre fondo oscuro. La interfaz sigue esa identidad: neón morado/cian, Inicio, Buscar y Biblioteca, tarjetas «Para ti», ficha de álbum, mini-reproductor y reproductor grande con anillo de luz. No copia la cara de Deezer, Spotify ni YouTube, y no promete funciones que no tenga: nada de PRO, turbo, «sin anuncios» ni generar canciones en la interfaz actual.

## Descripción corta

> Sonavia es una app Android de música con identidad neón propia y un motor único que elige, aprende y recuerda qué camino entrega cada canción completa. Busca, reproduce, arma radio y biblioteca, descarga para escuchar sin red y muestra un diagnóstico honesto de la rama que devolvió el audio.

### Descripción breve para GitHub

> App Android de música con motor OMEGA único: rutas que devuelven o se destruyen, pesos aprendidos en el dispositivo y diagnóstico honesto de caminos.

## Para quién es

Hoy es una app personal y de prueba para Arias, pensada para su HONOR y para validar el motor único en uso diario. AlfaMusic sigue como laboratorio y Redivider como app estable; Sonavia vive aparte, con paquete y firma propios, y se instala junto a ellas sin pisar sus datos.

La idea de llevarla a GitHub con una cara comercial existe, pero **todavía no está publicada ni decidida la licencia**. Se ha hablado de GPL3 para proteger el motor y de MIT para una difusión más permisiva; esa elección sigue abierta.

## Qué hace hoy

- Inicio con buscador, escuchado recientemente y «Para ti».
- Buscar canciones, álbumes y artistas; también acepta enlaces pegados o compartidos.
- Ficha de álbum y listas de canciones.
- Reproductor grande con portada, anillo de luz, letra, cola, aleatorio y repetir.
- Mini-reproductor, reproducción en segundo plano con notificación y MediaSession.
- Radio larga, favoritos, playlists, historial y posición recordada.
- Descargas para escuchar sin red y precarga de la siguiente canción.
- Diagnóstico escondido en ajustes (⚙), copiable y redactado, con la tabla de caminos del último intento.

## Cómo funciona, en llano

Sonavia no apuesta todo a una sola ruta. Su motor abre **caminos** —ramas— en un orden aprendido. Cada rama es una decisión distinta de entrega. Si una devuelve la canción completa, los demás portales se cierran y esa rama gana peso. Si muere, se destruye con la causa anotada y se sigue con la siguiente. Resolver una canción no basta: para ganar peso, la rama tiene que entregar el audio completo pasando de 1 MB; en HLS, tienen que llegar todos los segmentos.

Es la idea del vidente que Arias corrigió el 30 de diciembre de 2026: no se trata de ver el futuro, sino de lanzar variantes, recorrer caminos según decisiones y quedarse con el que sobrevive.

### Ramas principales

Solo mandan las rutas probadas completando:

| Rama | Peso inicial | Papel |
|---|---:|---|
| `HLS_IOS_PRODUCER` | 0.50 | Principal: audio HLS por segmentos desde el manifiesto que mejor entrega. |
| `CLASSIC_IOS_PRODUCER` | 0.35 | Segunda pierna principal: enlace directo que completa. |
| `CLASSIC_VISIONOS` | 0.08 | Sube solo si la memoria local del teléfono la respalda. |
| `HLS_VISIONOS` | 0.04 | Último recurso; su manifiesto ha llegado estrangulado. |
| `WEB_REMIX_CAZADOR` | 0.03 | Respaldo final con receta de firma y parámetro `n`. |

Las rutas que cortan al primer mega o responden anti-bot/UNPLAYABLE no son principales. Si una rama recibe anti-bot, se enfría solo esa rama; Sonavia no rota identidad ni cambia el agente como reacción a un bloqueo. Esa es una línea de diseño de Arias.

## Arquitectura

Sonavia es Java nativo para Android, ligera para pantalla 720p, con `minSdk 26` y `targetSdk 36`. Su paquete es `com.arias.sonavia` y usa una firma fija propia para instalar versiones encima conservando datos.

El centro es **`OmegaMotor`**, la API única del motor OMEGA. Reúne sin duplicar las piezas ya probadas:

- búsqueda, sugerencias, inicio, exploración, radio, letra y ficha;
- biblioteca, favoritos, playlists, historial, posiciones y respaldo;
- cola que salta canciones muertas sin castigar una caída de red;
- descargas por ramas y de colecciones;
- HLS propio con descarga por segmentos, reanudación y escalón de calidad de emergencia;
- OMEGA ROUTER y pesos de rama aprendidos en el dispositivo;
- cortacircuitos por mecanismo y diagnóstico redactado;
- puertas inyectables para el HLS paralelo, el Cazador y una futura torre/buzón.

El HLS paralelo ×2 y el ejecutor del Cazador se enlazan desde la capa probada de AlfaMusic en vez de duplicarse. El reproductor usa AndroidX Media3/ExoPlayer, pieza de terceros bajo Apache 2.0.

## Historia breve

Sonavia es el punto donde se juntaron varias líneas del trabajo de Arias:

1. **extractorOMEGA** nació el 22 de diciembre de 2026 como motor propio para no depender de un único extractor.
2. **AlfaMusic** sirvió de laboratorio y **BetaMusic** probó el motor reforzado con otra cara.
3. **Redivider** llevó lo mejor de ambas a una app estable con HLS, OMEGA ROUTER y monitoreo por buzón.
4. El **Cazador OMEGA** aprendió a buscar recetas de firma y `n` cuando cambia el reproductor; la simulación de 15 ramas y 15 subramas mostró que el territorio vivo seguía siendo IOS_PRODUCER clásica y HLS.
5. Arias diseñó los **caminos**: abrir un portal, mandar una variante; si funciona devuelve, si no se destruye la rama. También propuso una **torre negra** que vigile desde arriba, todavía sin conectar.
6. El 31 de diciembre ordenó juntar todo en un solo motor y dejar como principales las rutas que sí funcionan. Como Alfa y Redivider ya funcionaban tal cual, el motor se probó en una app nueva: **Sonavia**.

Las primeras versiones corrigieron fallos reales vistos en el HONOR: búsqueda sin resultados por filtros mal nombrados (0.2), toque que no seleccionaba si el servicio aún no existía (0.3), y barra de tiempo/scroll de cola que se peleaban con el refresco (0.4).

## Estado real

Versión actual: **Sonavia 0.4** (`versionCode 4`), APK de **3,291,586 bytes**, SHA-256 `2c3d246bf9f154034019d400fd186f3fbc7a6b520ffd059da07e55089ab885be`.

Pruebas sin red registradas: SonaviaLogic **33/33** y motor único **20/20**, con lint de release en 0 errores. AlfaMusic 1.4, Redivider 0.6 y BetaMusic 0.2 quedaron intactas durante la construcción.

En el HONOR de Arias, el diagnóstico del 31 de diciembre de 2026 mostró uso real, no solo arranque:

- Estado: sonando desde caché completa, cola de 50.
- `HLS_IOS_PRODUCER`: **ok=9, fail=0**, peso aprendido **0.62** desde el 0.50 inicial.
- Último camino: **DEVUELVE 3,826,662 bytes en 1,704 ms**.
- Cortacircuitos cerrado; las demás ramas no hicieron falta.
- Cazador con puerta conectada, todavía sin receta porque no ha sido necesario usar el respaldo.
- Torre sin conectar.

Eso prueba que el motor único suena y aprende en su teléfono. No prueba todavía una semana completa de uso, radio larga bloqueada en Sonavia, descarga en modo avión ni que todas las ramas de respaldo completen en ese dispositivo.

## Límites honestos

- Sonavia depende de rutas de entrega que pueden cambiar. Si una rama muere, el motor la enfría y prueba otra, pero ninguna ruta está garantizada para siempre.
- Reproducir o descargar audio de YouTube fuera de su app vive en zona gris frente a sus términos. El uso personal y de bajo perfil no equivale a una publicación comercial segura; publicar el motor podría atraer reclamos o la bajada del repositorio.
- **WEB_REMIX con Cazador** es respaldo final, no principal. En el HONOR ha respondido 403 con 0 bytes en pruebas anteriores, y en Sonavia el cazador aún no ha necesitado cazar receta.
- No implementa SABR completo ni generación de PO token; solo detección y puertas dormidas donde el motor ya las tenía.
- No reproduce video.
- No tiene todavía catálogo Deezer tipo «TMDB de audio». Esa idea —metadatos y previas limpias para descubrir, con el audio resuelto por el motor— quedó propuesta, no metida.
- La torre negra/buzón está diseñada como puerta opcional, pero no está desplegada ni conectada. Sonavia no necesita servidor para sonar hoy.
- La licencia del código propio no está decidida. Antes de publicar habría que separar con claridad código propio, piezas de terceros y sus licencias.

## Próximos pasos posibles, sin aprobar

1. Dejar Sonavia unos días en uso real: radio larga con pantalla bloqueada, descarga en modo avión, playlists, letra, cola y reapertura con posición recordada.
2. Decidir si entra el catálogo tipo TMDB de audio para descubrimiento con metadatos limpios.
3. Decidir si la torre negra vigila desde un buzón o servidor, y con qué límites.
4. Si se publica, elegir nombre de repositorio, licencia —GPL3, MIT u otra—, limpieza del código y qué partes quedan fuera.
5. Solo después de sostenerse, valorar si el motor único entra a Redivider. Esa puerta sigue siendo de Arias.

## Frase de proyecto

**Sonavia no adivina el camino: lo recorre, aprende cuál vive y devuelve la canción.**
