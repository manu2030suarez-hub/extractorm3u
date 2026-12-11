# Xuper Inspector

Proyecto Android nativo (Kotlin + Jetpack Compose) para gestionar listas M3U/M3U8 locales. Interfaz en español y tema oscuro.

## Compilar APK sin Android Studio
El repositorio incluye GitHub Actions. Cada push a `main` compila un APK debug y lo publica como artifact `XuperInspector-debug-apk`. También se puede ejecutar manualmente desde Actions.

## Funciones incluidas
- Importar archivos M3U/M3U8 desde el almacenamiento del dispositivo.
- Analizar entradas EXTINF, grupos y metadatos TVG.
- Buscar, marcar favoritos, copiar URL y exportar listas M3U.

## Limitaciones actuales
La extracción directa del tráfico de Xuper, captura VPN/PCAP y reproducción multimedia no están implementadas en esta versión. No se extraen URLs protegidas por DRM, sesiones autenticadas ni contenido cifrado.

## Requisitos
Android 11 o superior (API 30+). El APK de Actions es una compilación debug para pruebas.

## Captura DNS local (rama experimental)
La rama `feature/local-network-capture` añade un servicio Android `VpnService` que enruta únicamente las consultas DNS tradicionales (UDP/53) a un endpoint DNS virtual privado. El servicio las reenvía al servidor DNS que ya utiliza el dispositivo mediante un socket protegido contra el bucle VPN y guarda los dominios consultados en el almacenamiento privado de la app como JSONL y permite compartir exportaciones JSON, CSV y TXT. El tráfico TCP/UDP restante continúa por la conexión normal del dispositivo.

Si Android informa que DNS privado/DoT está activo, o detecta otra VPN, la captura se cancela para no degradar esa configuración. La captura puede limitarse a un paquete Android indicado por el usuario. Si el campo se deja vacío, se aplica a todas las aplicaciones. Esta función no inspecciona DNS-over-HTTPS (DoH) ni DNS-over-TLS (DoT), no descifra HTTPS/TLS ni obtiene cuerpos de respuesta HTTP. Tampoco elude DRM, autenticación o certificate pinning. La compatibilidad depende de que Xuper utilice DNS tradicional y respete el DNS configurado por Android.

Esta implementación es experimental y requiere pruebas en un dispositivo real antes de considerarse estable.

## Pruebas automatizadas
La rama incluye pruebas unitarias de parseo DNS, validación del endpoint virtual y construcción de respuestas IPv4/UDP. Se ejecutan con `gradle testDebugUnitTest` junto con la compilación de APK.
