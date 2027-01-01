# Sonavia

**[⬇️ Descargar Sonavia 0.4 (APK)](https://github.com/sotlyaeli-cell/Motor-omega-/releases/download/V0.4/Sonavia.0.4.apk)**

**La vía del sonido.**

> Sonavia es una app Android de música con identidad neón propia y un motor único que elige, aprende y recuerda qué camino entrega cada canción completa. Busca, reproduce, arma radio y biblioteca, descarga para escuchar sin red y muestra un diagnóstico honesto de la rama que devolvió el audio.

## Licencias por pieza

Este repositorio tiene dos piezas con licencias distintas:

| Carpeta | Pieza | Licencia |
|---|---|---|
| [`motor/`](motor/) | Motor OMEGA (extractorOMEGA + OmegaMotor, HLS, router de caminos, Cazador) | **GPL-3.0** — ver [`motor/LICENSE`](motor/LICENSE) |
| [`sonavia/`](sonavia/) | App Sonavia (interfaz y servicio) | **MIT** — ver [`sonavia/LICENSE`](sonavia/LICENSE) |

La app enlaza el motor como fuentes al compilar; quien distribuya el binario
completo debe respetar la GPL-3.0 del motor. Las dependencias de terceros se
declaran en [`NOTICE`](NOTICE).

## Cómo funciona, en llano

Sonavia no apuesta todo a una sola ruta. Su motor abre **caminos** —ramas— en
un orden aprendido en el dispositivo. Si una rama devuelve la canción
completa, los demás portales se cierran y esa rama gana peso. Si muere, se
destruye con la causa anotada y se sigue con la siguiente. Solo mandan las
rutas probadas completando: HLS principal, clásica como segunda pierna,
VISIONOS según memoria local y WEB_REMIX con Cazador solo como respaldo final.
Si una rama recibe anti-bot, se enfría solo esa rama; no se rota identidad
como reacción a un bloqueo.

## Compilar

Requisitos: JDK 17, Android SDK (compileSdk 36) y Gradle con Android Gradle
Plugin 9.5.3.

```bash
cd sonavia
gradle assembleRelease
```

El APK de release se firma con tu propio keystore, fuera del repositorio
(ver `.gitignore`). Sin firma propia, `assembleDebug` sirve para probar.
El icono de Sonavia —la onda que se curva en una S-vía y cruza el portal—
va como vector XML en `sonavia/app/src/main/res/drawable/`, sin binarios.

## Estado honesto

- Versión actual de la app: **0.4**. En uso real en el teléfono de su autor,
  la rama HLS principal completó 9/9 canciones y aprendió peso 0.62; una
  canción completa de 3,826,662 bytes bajó en 1,704 ms.
- Pruebas sin red: motor y lógica de la app en `motor/tests/` y
  `sonavia/tests/`.
- No implementa SABR completo ni generación de PO token; no reproduce video.
- El respaldo WEB_REMIX/Cazador necesita una receta local que **no se incluye
  en este repositorio** (contiene código de reproductor de terceros); sin
  ella, esa rama duerme y el diagnóstico lo dice.
- Reproducir o descargar audio de servicios de terceros fuera de sus apps
  puede contravenir sus términos. Este proyecto se publica como código
  abierto para estudio y uso personal; cada quien responde por su uso.

## Historia

extractorOMEGA nació como motor propio para no depender de un único
extractor. AlfaMusic fue el laboratorio, BetaMusic probó el motor reforzado
y Redivider llevó lo mejor de ambas a una app estable. El Cazador aprendió a
buscar recetas cuando cambia el reproductor, y los **caminos** —abrir un
portal, mandar una variante; si funciona devuelve, si no se destruye la
rama— juntaron todo en un solo motor. Sonavia es la app comercial que lo
prueba en uso real.

**Sonavia no adivina el camino: lo recorre, aprende cuál vive y devuelve la canción.**
