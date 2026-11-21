# Protocolos utilizados

## 1. Descubrimiento de cámaras

La búsqueda combina varias técnicas porque muchas cámaras económicas (Yoosee, V380) implementan ONVIF de forma parcial o nula.

| Paso | Qué hace | Qué obtiene |
|---|---|---|
| Interfaz y subred | `NetworkInterface` → IPv4 privada y máscara de la red activa (WiFi o Ethernet). Se limita a /24 aunque la máscara sea mayor. | Lista de direcciones a revisar |
| ONVIF WS-Discovery | Mensaje SOAP `Probe` (tipos `dn:NetworkVideoTransmitter` y `tds:Device`) por UDP multicast a `239.255.255.250:3702`, en cada interfaz. Android exige un `MulticastLock`. | `ProbeMatch`: identificador estable `urn:uuid`, URL del servicio (`XAddrs`), *scopes* con nombre, hardware y a veces MAC |
| Escaneo TCP | Conexión a 554, 8554, 10554 (RTSP), 80, 8080, 8000, 8899 (web/ONVIF), 5000, 34567 (DVR/IPC chinos). 48 en paralelo, 400 ms de espera. | Puertos abiertos |
| Sondeo RTSP | `OPTIONS` y `DESCRIBE` **sin credenciales**. | Cabecera `Server`, si pide contraseña, `realm` del desafío 401 (suele revelar el fabricante) |
| Sondeo HTTP | `GET /` | `Server`, `<title>`, `realm` |
| ARP | Lectura de `/proc/net/arp` tras el escaneo. | MAC (solo Android ≤ 9; Android 10+ lo bloquea) |
| ONVIF SOAP (al agregar) | `GetSystemDateAndTime` (sin clave, para corregir relojes desfasados), `GetDeviceInformation`, `GetCapabilities`, `GetProfiles`, `GetStreamUri`. Autenticación **WS-UsernameToken PasswordDigest** = Base64(SHA-1(nonce + created + contraseña)) y, si el equipo la pide, HTTP Digest. | Fabricante, modelo, firmware y **URL RTSP exacta** de cada perfil |
| Rutas conocidas (al agregar, sin ONVIF) | `DESCRIBE` con las credenciales del usuario sobre las rutas típicas de la marca. Se detiene ante el primer 401. | Ruta principal y secundaria |

La marca se deduce de textos que el equipo publica (nombre ONVIF, `Server`, `realm`, título web). Nunca se prueban contraseñas.

## 2. Relocalización si cambia la IP

El grabador avisa tras 3 fallos de red seguidos. El servicio intenta, como mucho cada 5 minutos por cámara:
1. **ONVIF**: WS-Discovery y comparación del `urn:uuid` guardado.
2. **MAC**: tabla ARP (si Android lo permite).
3. **RTSP**: equipos con el puerto RTSP abierto que no sean otra cámara configurada; `DESCRIBE` con **las credenciales de esa cámara**, en su ruta, **solo con Digest** (la contraseña no viaja en claro hacia equipos desconocidos). Si responde uno solo, es ese. Si responden varios, se desempata con la firma del flujo (códec + SPS); si sigue habiendo empate, no se cambia nada y se muestran las IP posibles.

## 3. RTSP / RTP (vista en vivo y grabación)

- **Vista en vivo y reproducción**: LibVLC 3.6 (RTSP sobre TCP o UDP según la cámara, decodificación por hardware).
- **Grabación**: motor propio en `core/`, independiente de VLC:
  - RTSP 1.0: `OPTIONS` → `DESCRIBE` → `SETUP` por pista → `PLAY`; *keep-alive* con `GET_PARAMETER` (si la cámara lo anuncia) u `OPTIONS` al 60 % del *timeout* de sesión; RTCP *Receiver Report* cada 5 s.
  - Autenticación Digest MD5 (con y sin `qop=auth`) y Basic. Las URLs que viajan por la red no llevan usuario ni contraseña.
  - Transporte: TCP intercalado (`$` + canal + longitud) o UDP (par de puertos par/impar).
  - Depaquetizado RTP: **H.264** (RFC 6184: NAL simple, STAP-A, FU-A), **H.265** (RFC 7798: NAL simple, AP, FU), **AAC** (RFC 3640 `mpeg4-generic`, varios AU por paquete), **G.711** A-law/µ-law (PT 8/0), **L16**. Si se pierde un fragmento, se descarta ese NAL completo.
  - Parámetros de vídeo: `sprop-parameter-sets` del SDP o los SPS/PPS/VPS que llegan en el flujo; del SPS se obtiene la resolución.

### Dirección de las pistas en el SDP (corregido en 2.1)
En el SDP de una cámara, `a=sendonly` significa que **la cámara envía** (audio y vídeo normales) y `a=recvonly` que **la cámara recibe** (canal de retorno para hablar). La versión 2.0 lo interpretaba al revés: descartaba el audio normal de las cámaras que marcan sus pistas como `sendonly` (por eso la vista en vivo, que usa VLC, sí sonaba y la grabación no) y buscaba el canal para hablar en la pista equivocada. La dirección también puede venir a nivel de sesión (antes de la primera línea `m=`); se respeta. Además ya no se descartan paquetes cuyo tipo de payload no coincide con el SDP (algunas cámaras lo cambian): la pista la identifica el canal/puerto.

Cada cámara guarda un **diagnóstico de pistas** (p. ej. `audio sendonly PCMA/8000 → se graba`) visible en *Cámaras → editar*.

### Por qué las grabaciones de la versión 1 no tenían audio
La versión 1 grababa con VLC en MPEG-TS. Yoosee/V380 envían audio **G.711**, que el muxer MPEG-TS de VLC no admite: la pista se descartaba sin aviso. Ahora:
- G.711 se decodifica a **PCM 16 bits** (tabla exacta; la decodificación es sin pérdida respecto a lo que envió la cámara) y se guarda como `A_PCM/INT/LIT`.
- AAC se copia tal cual (`A_AAC` + AudioSpecificConfig del SDP).
- Si la cámara usa otro códec de audio, se graba solo el vídeo y se **informa**.

### Sincronía audio/vídeo
- Si la respuesta a `PLAY` trae `RTP-Info` con `rtptime` para todas las pistas, ambas se alinean al mismo instante de inicio (exacto).
- Si no, cada pista se alinea por la hora de llegada con un estimador de retardo mínimo durante el primer segundo; después queda fijo. En una red local el error típico es de decenas de milisegundos.

### Segmentación sin pérdida
La sesión RTSP **no se corta** al cambiar de archivo. Cuando vence la duración, el siguiente fotograma clave abre el archivo nuevo; el audio que llega con marca de tiempo anterior a ese fotograma sigue yendo al archivo viejo durante 2 s más. Resultado: cada segmento empieza con imagen completa y no hay huecos de audio.

### Contenedor Matroska (MKV)
- Se escribe en modo "en vivo": Segment y Clusters con tamaño desconocido; cada Cluster se vuelca a disco. Un corte de luz deja un archivo reproducible.
- Al cerrar bien se completan tamaños, duración, índice (`Cues`) y `SeekHead`, para que el avance/retroceso sea rápido.
- El vídeo conserva el orden real de presentación (fotogramas B); el audio se mantiene estrictamente creciente.

## 4. Audio bidireccional (hablar por la cámara)

**No es parte de RTSP estándar.** Solo se activa si la cámara lo anuncia:
- **ONVIF Audio Backchannel** (Streaming Spec): `DESCRIBE` con `Require: www.onvif.org/ver20/backchannel`. Una cámara compatible responde con una pista de audio adicional marcada `a=recvonly` (la cámara recibe), a veces con varios códecs; se elige G.711. Si responde `551 Option not supported` o no hay esa pista → «Dispositivo no compatible».
- Al hablar: `SETUP` de esa pista (TCP intercalado) + `PLAY`; el micrófono (8 kHz, 16 bits) se codifica a **G.711 µ-law o A-law** (según el SDP) y se envía en paquetes RTP de 20 ms por el canal intercalado.
- La vista en vivo se silencia mientras hablas para evitar eco.
- **ONVIF Profile T** define este backchannel; muchas cámaras Profile S también lo implementan. Las cámaras **Yoosee** y **V380** normalmente usan protocolos propietarios (P2P del fabricante) para hablar, no documentados; **no están implementados**. La arquitectura (`TalkbackProvider` + `TalkbackRegistry`) permite agregar un proveedor por fabricante sin tocar la vista ni la grabación.
