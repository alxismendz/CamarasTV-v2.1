# Limitaciones conocidas

## Red y descubrimiento
- **Aislamiento de clientes WiFi, VLAN o redes de invitados**: si el router no deja que los equipos se vean entre sí, no hay forma de descubrir ni conectar la cámara desde la app.
- **Multicast bloqueado**: sin multicast no funciona WS-Discovery; el escaneo TCP sigue funcionando.
- **MAC y fabricante por MAC**: Android 10+ no permite leer la tabla ARP; en esos equipos la MAC solo aparece si la cámara la publica por ONVIF. No se incluye una base de datos de fabricantes por MAC (OUI).
- El escaneo se limita a una /24 (254 direcciones) de la red actual o al rango configurado, y solo a direcciones privadas.
- La relocalización automática por cambio de IP la hace el servicio de grabación: solo cubre cámaras marcadas para **grabar**.
- Si dos cámaras idénticas usan la misma contraseña y Android no deja leer las MAC, la relocalización puede quedar «ambigua»; entonces no cambia nada y muestra las IP posibles.
- Solo red local. Para ver desde fuera de casa hace falta una VPN a tu red (no se usan las nubes de los fabricantes).

## Cámaras
- **V380 Pro**: muchas traen RTSP desactivado; algunos modelos no tienen RTSP en absoluto. Esas cámaras solo funcionan con la app/nube del fabricante.
- Se graban vídeo **H.264 y H.265**. MJPEG u otros códecs de vídeo no se graban (se informa).
- Audio grabable: **G.711 A-law/µ-law, AAC (mpeg4-generic), L16**. Otros (G.726, AAC-LATM, Opus…) → se graba solo vídeo y se informa.
- **Hablar por la cámara** solo funciona con cámaras que implementen **ONVIF backchannel** con G.711. Yoosee y V380 usan normalmente protocolos propietarios no documentados: en ellas el botón mostrará «Dispositivo no compatible».
- Algunas cámaras limitan las conexiones simultáneas. Cada cámara usa hasta 2 conexiones a la vez (grabación + vista); la app del fabricante abierta en un celular también consume conexiones.

## Grabación
- El audio G.711 se guarda como PCM (sin pérdida, ~58 MB/h por cámara). No se recomprime a AAC.
- Sin `RTP-Info` en la respuesta de la cámara, la sincronía audio/vídeo se basa en la hora de llegada (error típico de decenas de ms en LAN).
- Al conectar, la grabación empieza en el primer fotograma clave (normalmente 1–4 s).
- La carpeta propia de la app en USB/SD se borra al desinstalar la app (usa «ruta personalizada» para evitarlo).
- Los MKV con audio PCM se reproducen en VLC (Android, PC, Mac). Algunos reproductores básicos de TV podrían no reproducir el audio PCM dentro de MKV.

## Android / TV box
- Abrir la app automáticamente al encender: algunos TV box con Android 10+ lo bloquean; la grabación sí arranca en segundo plano.
- Los «limpiadores de memoria» y ahorros de energía agresivos de algunos TV box pueden cerrar el servicio: excluye la app.
- Hablar requiere un micrófono: muchos TV box no tienen; sirve un micrófono USB si Android lo reconoce.
- Android 5.x: las contraseñas se cifran con una clave guardada en los datos privados de la app (Android Keystore con AES solo existe desde Android 6).

## Estado de las pruebas
Ver [PRUEBAS.md](PRUEBAS.md): el motor se probó en un laboratorio con ffmpeg; **falta probar con cámaras reales y en TV box**, y el APK aún no se ha compilado con el SDK real.
