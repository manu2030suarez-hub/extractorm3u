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

## Rama experimental: captura local
La rama `feature/local-network-capture` incorpora la declaración del servicio Android `VpnService` y un prototipo que resume cabeceras IPv4, puertos TCP/UDP y nombres de consultas DNS que viajen sin cifrar. Los registros se guardan en almacenamiento privado de la aplicación como JSONL.

**No está lista para activarse desde la interfaz:** el prototipo todavía no reenvía los paquetes del túnel hacia Internet. Si se iniciara ahora, podría interrumpir la conexión de la aplicación filtrada. Antes de habilitar el botón de captura hay que implementar y probar forwarding TCP/UDP/DNS, exclusión del propio socket con `protect()`, IPv6 o bloqueo explícito de IPv6, y cierre/reconexión segura.

No realiza MITM ni descifra HTTPS/TLS, no extrae cuerpos cifrados y no elude DRM, autenticación o certificate pinning.
