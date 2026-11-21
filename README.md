# Cámaras TV

Visor y grabador (NVR) para cámaras IP en **Android TV, TV box y teléfonos Android**.
Funciona en la red local, **sin las apps ni la nube de los fabricantes** (Yoosee, V380 Pro u otras compatibles con RTSP/ONVIF).

- **Buscar cámaras en mi red**: ONVIF WS-Discovery + escaneo TCP de puertos de vigilancia + sondeo RTSP/HTTP. No envía contraseñas durante la búsqueda.
- **Cuadrícula en vivo** y **pantalla completa** con audio, volumen y selección de pista.
- **Grabación continua con audio** en archivos MKV de 5–60 min. G.711 (A-law/µ-law) se convierte a PCM sin pérdida; AAC se copia tal cual. El cambio de archivo ocurre en un fotograma clave **sin cortar la conexión**, así que no se pierde audio entre segmentos.
- **Borrado circular**: se borran primero los videos más antiguos cuando falta espacio.
- **Relocalización automática**: si el router le cambia la IP a una cámara, la app la vuelve a encontrar (identificador ONVIF → MAC → RTSP con sus propias credenciales).
- **Hablar por la cámara** (audio de retorno) en cámaras que anuncien **ONVIF backchannel**.
- Contraseñas **cifradas** con Android Keystore; nunca aparecen en registros.
- Navegable con el control remoto; aparece en el launcher de Android TV.

> Estado de las pruebas: el motor se probó contra un servidor RTSP de laboratorio alimentado por ffmpeg (ver [docs/PRUEBAS.md](docs/PRUEBAS.md)).
> **No se ha probado todavía con cámaras reales ni en un TV box.** Lee esa sección antes de confiar en la app para seguridad.

---

## 1. Obtener el APK

### Opción A — GitHub Actions (sin instalar nada)
1. Haz un *fork* o sube este repositorio a tu cuenta de GitHub.
2. Pestaña **Actions** → *Compilar APK* → **Run workflow**.
3. Al terminar (≈ 6–10 min) descarga el artefacto **CamarasTV-apk** (un .zip con `CamarasTV.apk`).

Cada compilación ejecuta también las pruebas unitarias del núcleo (`./gradlew :core:test`).

### Opción B — Android Studio
Abre la carpeta → *Build → Build APK(s)*. O en terminal: `./gradlew :app:assembleRelease`.

### Firma del APK (importante para actualizar)
Android solo instala una versión nueva **encima** de la anterior si ambas están firmadas con la misma clave.
El repositorio **no contiene ninguna clave**. Si no configuras una, el APK sale firmado con una clave de depuración temporal y para actualizar tendrás que desinstalar (y volver a agregar las cámaras).

Para usar tu propia clave (una sola vez):

```bash
keytool -genkeypair -v -keystore mi-clave.jks -alias camarastv -keyalg RSA -keysize 2048 -validity 10000
base64 -w0 mi-clave.jks > mi-clave.b64      # en macOS: base64 -i mi-clave.jks -o mi-clave.b64
```

En tu repositorio de GitHub: *Settings → Secrets and variables → Actions → New repository secret*:

| Secreto | Valor |
|---|---|
| `KEYSTORE_BASE64` | contenido de `mi-clave.b64` |
| `KEYSTORE_PASSWORD` | contraseña del almacén |
| `KEY_ALIAS` | `camarastv` |
| `KEY_PASSWORD` | contraseña de la clave |

Guarda `mi-clave.jks` fuera del repositorio (el `.gitignore` ya bloquea `*.jks`). Para compilar en tu equipo con tu clave, exporta `CAMARASTV_KEYSTORE`, `CAMARASTV_STORE_PASSWORD`, `CAMARASTV_KEY_ALIAS` y `CAMARASTV_KEY_PASSWORD`.

## 2. Instalar en el TV box
1. Copia `CamarasTV.apk` a una memoria USB y conéctala al TV box (o usa la app *Downloader*).
2. Ábrelo con un explorador de archivos y permite «Instalar apps desconocidas».
3. Aparecerá **Cámaras TV** en el menú de apps.

> La versión 2.0 usa el identificador `org.camarastv`. Si tenías instalada la 1.0 (identificador anterior), se instala como app aparte: desinstala la vieja cuando termines de migrar.

## 3. Preparar las cámaras (una sola vez)

La app se conecta por **RTSP** dentro de tu red. El TV box y las cámaras deben estar en la **misma red** (WiFi o cable al mismo router).

**Yoosee**: en la app Yoosee, *Configuración → Seguridad / Conexión NVR / RTSP*: activa RTSP y pon una contraseña. En Cámaras TV: usuario `admin` y esa contraseña. Rutas habituales: `/onvif1` (principal) y `/onvif2` (secundaria).

**V380 Pro**: pon usuario y contraseña a la cámara en la app V380. Muchas V380 traen RTSP **desactivado de fábrica**; un método de la comunidad que funciona en varios modelos: en una microSD (FAT32) crea `ceshi.ini` con

```
[CONST_PARAM]
rtsp = 1
```

inserta la tarjeta, enciende la cámara, espera ~5 min, apágala, saca la tarjeta y borra el archivo. Rutas habituales: `/live/ch00_0` y `/live/ch00_1`.

Después de este paso **no necesitas volver a abrir** las apps Yoosee/V380: Cámaras TV se conecta directo.

## 4. Cámaras compatibles

Funciona con **cualquier cámara que entregue vídeo H.264 o H.265 por RTSP** en la red local, de cualquier marca. Las que además hablan **ONVIF** se descubren y configuran solas (la app pide sus rutas exactas con `GetStreamUri`).

Rutas predefinidas incluidas (se pueden cambiar a mano):

| Marca | Principal | Secundaria |
|---|---|---|
| Yoosee | `/onvif1` | `/onvif2` |
| V380 Pro | `/live/ch00_0` | `/live/ch00_1` |
| Hikvision / HiLook / EZVIZ | `/Streaming/Channels/101` | `/Streaming/Channels/102` |
| Dahua / Imou / Amcrest | `/cam/realmonitor?channel=1&subtype=0` | `…subtype=1` |
| Reolink | `/h264Preview_01_main` | `/h264Preview_01_sub` |
| TP-Link Tapo / VIGI | `/stream1` | `/stream2` |
| ONVIF / genérica | la entrega la cámara por ONVIF, o una URL `rtsp://…` completa |

**No funcionan** las cámaras que solo transmiten por la nube del fabricante sin RTSP ni ONVIF (p. ej. algunas Ring, Arlo, Blink, Xiaomi o modelos económicos sin RTSP).

Para agregar una marca al código: una línea en `Brand` (`app/.../Camera.kt`), sus palabras clave en `FoundDevice.brandGuess` (`core/.../Discovery.kt`) y, si tiene un sistema propio para hablar, un `TalkbackProvider` en `TalkbackRegistry`. La grabación y la vista no cambian.

## 5. Agregar cámaras

### Automático
*Cámaras* → **BUSCAR CÁMARAS EN MI RED**. Para cada equipo verás IP, nombre, fabricante probable, modelo (si lo anuncia), puerto RTSP, si es ONVIF, MAC (si Android la deja leer) y si ya está agregado.
Elige uno → **Probar y agregar** → escribe usuario y contraseña. La app obtiene las rutas por ONVIF (`GetStreamUri`) o, si no hay ONVIF, prueba las rutas conocidas de la marca **con tus credenciales**. Si la contraseña es rechazada, se detiene en el primer intento para no bloquear la cámara.

El rango de búsqueda es la subred /24 de tu red (configurable en *Ajustes → Rango de búsqueda*; solo se aceptan direcciones privadas).

### Manual
*Cámaras* → **+ Agregar a mano**: nombre, marca, fabricante, modelo, IP, puerto, usuario, contraseña, rutas, transporte (TCP/UDP), grabar, grabar audio. *Probar conexión* muestra el códec de vídeo y si hay audio y de qué tipo.

### IP fija o reservada
Lo más fiable es **reservar la IP de cada cámara en el DHCP del router** («reserva de dirección», «IP estática por MAC»). Si aun así cambia, la app la busca de nuevo (ver protocolos).

**La búsqueda no puede garantizar resultados** si el router aísla los clientes WiFi («aislamiento AP»), si las cámaras están en otra red/VLAN (p. ej. red de invitados) o si el router bloquea el multicast. En esos casos agrega la cámara a mano con la IP que ves en la lista de clientes del router.

## 6. Uso con el control remoto

| Pantalla | Teclas |
|---|---|
| Cuadrícula | Flechas: elegir · OK: pantalla completa |
| En vivo | ◀ ▶ cambiar cámara · ▲ ▼ volumen · **mantener OK: hablar** · MENÚ: pista de audio |
| Grabación | OK pausa · ◀ ▶ ±10 s · ▲ ▼ archivo anterior/siguiente · MENÚ: pista de audio |

En celular: tocar izquierda/derecha = ◀ ▶; el botón 🎤 se mantiene pulsado para hablar.

El botón de micrófono muestra: *Micrófono desactivado*, *Mantén OK para hablar*, *Transmitiendo audio* o *Dispositivo no compatible*. Usa el micrófono del equipo o uno USB si Android lo reconoce como entrada.

## 7. Grabación y almacenamiento

*Ajustes → Unidad de almacenamiento*: memoria interna, USB o SD (carpeta de la app; Android la borra al desinstalar) o **ruta personalizada en USB** (sobrevive a la desinstalación; requiere «Acceso a todos los archivos»).

Archivos: `grabaciones/cam_<id>/AAAAMMDD_HHMMSS.mkv` — vídeo H.264/H.265 + audio PCM o AAC. Se abren con VLC en cualquier equipo. Si se corta la luz, el archivo en curso sigue siendo reproducible.

Borrado: se mantiene libre al menos el mínimo configurado (por defecto 2 GB, máximo 30 % del disco) y, opcionalmente, un tope total.

Consumo aproximado por cámara: 720p ≈ 0,4–0,7 GB/h; 1080p ≈ 0,7–1,3 GB/h. El audio G.711 guardado como PCM agrega ≈ 58 MB/h.

**Audio**: *Ajustes → Audio en las grabaciones* (general) y la casilla de cada cámara. La app informa por cámara si se graba con audio, si la cámara no envía audio o si su códec no es compatible: nunca marca «con audio» si no lo hay.

## 8. Seguridad y privacidad
- Las contraseñas se guardan cifradas (AES-GCM con clave en Android Keystore; en Android 5 con clave aleatoria privada de la app) y no se incluyen en copias de seguridad.
- Los registros pasan por un filtro que elimina usuario:contraseña de URLs, cabeceras `Authorization` y contraseñas ONVIF.
- Por la red, la contraseña RTSP viaja con **Digest** cuando la cámara lo ofrece; si la cámara solo acepta Basic (texto codificado, no cifrado), se usa únicamente con la cámara que configuraste. La relocalización automática **solo usa Digest**.
- El descubrimiento nunca prueba contraseñas y no sale de las direcciones privadas.
- Este repositorio no contiene claves, IP ni datos personales.

## 9. Documentación
- [docs/PROTOCOLOS.md](docs/PROTOCOLOS.md) — cómo funciona cada parte (RTSP, RTP, ONVIF, MKV, backchannel).
- [docs/PRUEBAS.md](docs/PRUEBAS.md) — qué se probó, cómo, y qué falta probar.
- [docs/LIMITACIONES.md](docs/LIMITACIONES.md) — limitaciones conocidas.
- `tools/bench/` — banco de pruebas reproducible (`tools/bench/run.sh`, requiere ffmpeg y kotlinc).

## Estructura

```
core/   Kotlin puro (sin Android), con pruebas JUnit
  RtspClient.kt      RTSP 1.0, Digest/Basic, TCP intercalado y UDP
  Sdp.kt, Rtp.kt     SDP; RTP → H.264, H.265, AAC, G.711, L16
  CodecConfig.kt     SPS → resolución; avcC / hvcC
  MkvWriter.kt       Matroska tolerante a cortes de luz
  CameraRecorder.kt  grabación por cámara: segmentos, reconexión, sincronía A/V
  Onvif.kt           WS-Discovery y SOAP (WS-UsernameToken, HTTP Digest)
  Discovery.kt       escaneo de red, sondeos, ARP, relocalización
  Talkback.kt        audio de retorno (ONVIF backchannel) y registro de proveedores
app/    Android (TV y teléfono)
  MainActivity, FullscreenActivity, CamerasActivity, CameraEditor, DiscoveryActivity,
  RecordingsActivity, SettingsActivity, RecordingService, TalkController, SecretStore…
tools/bench/  servidor RTSP de laboratorio y escenarios de prueba
```

Para agregar un fabricante: rutas en `Brand` (`app/.../Camera.kt`), reglas de identificación en `FoundDevice.brandGuess` (`core/.../Discovery.kt`) y, si tiene audio de retorno propio, un `TalkbackProvider` registrado en `TalkbackRegistry`.

## Licencias de terceros
La visualización usa **LibVLC** (LGPL 2.1+). El resto del código es de este proyecto; elige y agrega un archivo `LICENSE` antes de publicarlo.
