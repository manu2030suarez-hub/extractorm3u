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