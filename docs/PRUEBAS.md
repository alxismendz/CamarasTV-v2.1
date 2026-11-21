# Pruebas: qué se probó y qué no

## Cómo se probó
No se dispuso de cámaras Yoosee/V380, de un TV box ni del SDK de Android en el entorno de desarrollo.
Se montó un **laboratorio en 127.0.0.x** (`tools/bench/`):
- **ffmpeg 6.1.1** genera los flujos y los empaqueta en RTP (implementación independiente de la de esta app).
- Un servidor RTSP de prueba (`TestRtspServer.kt`) los sirve con autenticación Digest, por TCP o UDP, con y sin `RTP-Info`, y simula un canal de retorno ONVIF. Se validó primero con **ffprobe** como cliente independiente.
- Cada archivo grabado se verificó con **ffprobe** (pistas y códecs) y se decodificó completo con **ffmpeg** (sin errores, duración de audio y vídeo, frecuencia del tono).

Resultado: **99 de 99 verificaciones pasan** (`tools/bench/RESULTADOS.txt`) y **14 de 14 pruebas unitarias** (`core/src/test`).

> **Lección de la versión 2.0**: el primer laboratorio describía las pistas sin `a=sendonly`, a diferencia de muchas cámaras reales, y por eso no detectó que la grabación descartaba su audio. Desde la 2.1 el servidor de prueba marca las pistas como las cámaras reales (por pista y a nivel de sesión) y el canal de retorno como `recvonly`.

## Probado en el laboratorio (motor `core/`)

| # | Escenario | Resultado |
|---|---|---|
| 1 | H.264 + **G.711 A-law** (como Yoosee) | ✔ vídeo + audio PCM en cada segmento; tono de 440 Hz intacto |
| 2 | H.264 + **AAC** 16 kHz, sin RTP-Info (sincronía por llegada) | ✔ |
| 3 | **H.265** con fotogramas B + **G.711 µ-law** | ✔ (tras corregir el orden de presentación) |
| 4 | Cámara **sin audio** (y parámetros solo dentro del flujo) | ✔ archivo solo vídeo; estado «la cámara no envía audio» |
| 5 | **Segmentación**: segmentos de 8 s durante 27 s | ✔ ≥ 3 archivos por cámara; audio total = vídeo total (±0,6 s) |
| 6 | **4 cámaras simultáneas** + una IP inexistente + un puerto cerrado | ✔ las caídas no afectaron a las demás |
| 7 | Transporte **UDP** | ✔ |
| 8 | Contraseña incorrecta | ✔ estado «contraseña rechazada», reintento cada 60 s |
| 9 | Ruta inexistente | ✔ informada como 404 |
| 10 | **Cámara que se apaga y se enciende** (servidor detenido 6 s) | ✔ detecta la caída, se reconecta sola, archivo nuevo con audio |
| 11 | **Corte de luz** (copia del archivo mientras se graba) | ✔ el archivo sin cerrar se reproduce |
| 12 | Sondeo RTSP sin contraseña | ✔ identifica `Server`, `realm` y que pide clave |
| 13 | Escaneo TCP | ✔ encuentra el equipo RTSP, ignora los que no tienen puertos abiertos |
| 14 | WS-Discovery: análisis de `ProbeMatch` | ✔ uuid, XAddrs, nombre, hardware (respondedor **simulado, por unicast**) |
| 15 | ONVIF SOAP: `GetDeviceInformation`, `GetProfiles`, `GetStreamUri`, contraseña incorrecta | ✔ contra un servidor ONVIF **simulado** que verifica el PasswordDigest |
| 16 | Relocalización: nueva IP / IP de otra cámara / dos cámaras idénticas | ✔ encuentra / no la toma / no cambia nada |
| 17 | Audio de retorno: compatible / no compatible / 2 s de voz | ✔ la "cámara" recibe G.711 que ffmpeg decodifica como 1 kHz |
| 18 | Codificador y decodificador **G.711** | ✔ idénticos a ffmpeg en las 65 536 muestras |

## NO probado (falta hacerlo con equipos reales)

| Requisito | Estado |
|---|---|
| Detección de una cámara **Yoosee** real | ❌ sin probar |
| Detección de una cámara **V380 Pro** real | ❌ sin probar |
| Detección por **Ethernet** y por **WiFi** en una red real | ❌ sin probar (solo loopback) |
| WS-Discovery por **multicast** real | ❌ sin probar (en el laboratorio fue unicast) |
| Conexión RTSP a cámaras reales sin las apps oficiales | ❌ sin probar con este motor (la cámara Yoosee del usuario ya funcionaba por RTSP con la versión 1) |
| Reconexión al apagar/encender una cámara **real** | ❌ sin probar |
| Grabación con audio de una cámara **real** | ⚠ falló en 2.0 con una Yoosee real (solo vídeo); corregido en 2.1, **pendiente de confirmar** con la cámara |
| Reproducción de los MKV en **VLC para Android** | ❌ sin probar (los archivos se verificaron con ffmpeg/ffprobe) |
| Nuevo diseño de interfaz | ❌ no visto en pantalla (compilado contra *stubs*) |
| Funcionamiento en **Android TV / TV box** | ❌ sin probar |
| Compilación del APK 2.0 | ✔ compilada e instalada por el usuario (la vista en vivo con audio funcionó) |
| Compilación del APK 2.1 | ⚠ compilado aquí solo contra *stubs*; la compilación real ocurre en GitHub Actions |
| Botón de micrófono, `AudioRecord`, micrófono USB | ❌ sin probar en dispositivo |
| Cifrado con Android Keystore | ❌ sin probar en dispositivo |
| Cámaras reales con ONVIF backchannel | ❌ sin probar |

## Lista de verificación para la primera prueba real
1. Compilar en GitHub Actions; si falla, el registro de *Actions* indica el archivo y la línea.
2. Instalar en el TV box → *Cámaras* → *Buscar cámaras en mi red*. ¿Aparece la Yoosee? ¿Con ONVIF?
3. *Probar y agregar* con usuario `admin` y la contraseña RTSP.
4. Dejar grabando 30 min con segmentos de 10 min → abrir los MKV en VLC (TV box y PC) → ¿hay sonido?
5. Desenchufar la cámara 1 min y volver a enchufarla → ¿vuelve a «● grabando» sola?
6. Cambiar la IP de la cámara en el router → esperar ~2 min → ¿aparece «Nueva IP …»?
7. Pantalla completa → mantener OK → ¿«Dispositivo no compatible» o se oye en la cámara?
