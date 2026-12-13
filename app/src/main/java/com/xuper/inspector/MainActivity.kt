package com.xuper.inspector

import android.app.Activity
import android.content.Intent
import android.content.Context
import android.net.VpnService
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class Channel(val name: String, val url: String, val group: String = "", val logo: String = "", val favorite: Boolean = false, val tvgId: String = "", val attributes: Map<String, String> = emptyMap(), val options: List<String> = emptyList(), val extinf: String = "")

class MainActivity : ComponentActivity() {
    private var pendingIncomingIntent by mutableStateOf<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingIntent(intent)
        setContent { XuperInspectorApp(incomingIntent = pendingIncomingIntent) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(it: Intent?) {
        pendingIncomingIntent = it
    }
}

@OptIn(ExperimentalMaterial3Api::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Composable
fun XuperInspectorApp(saved: Pair<String, Playlist>? = null, incomingIntent: Intent? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var channels by remember { mutableStateOf(saved?.second?.channels ?: emptyList()) }
    var listHeader by remember { mutableStateOf(saved?.second?.header ?: "#EXTM3U") }
    var storageLoaded by remember { mutableStateOf(saved != null) }
    var pastedText by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<Channel?>(null) }
    var sourceName by remember { mutableStateOf(saved?.first ?: "Ninguna lista cargada") }
    var query by remember { mutableStateOf("") }
    var playlistUrl by remember { mutableStateOf("") }
    var jsonApiUrl by remember { mutableStateOf("") }
    val tlsPreferences = remember { context.getSharedPreferences("m3u_tls_settings", android.content.Context.MODE_PRIVATE) }
    var allowInsecureTls by remember { mutableStateOf(tlsPreferences.getBoolean("allow_insecure_tls", false)) }
    val savedXtream = remember { XtreamCredentialStore.load(context) }
    var xtreamServer by remember { mutableStateOf(savedXtream.server) }
    var xtreamUsername by remember { mutableStateOf(savedXtream.username) }
    var xtreamPassword by remember { mutableStateOf(savedXtream.password) }
    var allowInsecureXtream by remember { mutableStateOf(savedXtream.allowInsecureHttp) }
    var remoteLoading by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Listo para analizar archivos locales") }
    var selected by remember { mutableStateOf("Inicio") }
    val pageListState = rememberLazyListState()
    var drawer by remember { mutableStateOf(false) }
    var targetPackage by remember { mutableStateOf("") }
    var captureLines by remember { mutableStateOf(CaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100)) }
    var captureActive by remember { mutableStateOf(CaptureStore.isActive(context)) }
    var proxyActive by remember { mutableStateOf(ProxyCaptureStore.isActive(context)) }
    var proxyLines by remember { mutableStateOf(ProxyCaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100)) }
    var rootAvailable by remember { mutableStateOf(false) }
    var caFingerprint by remember { mutableStateOf("Calculando…") }

    val saveDispatcher = remember { Dispatchers.IO.limitedParallelism(1) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            caFingerprint = runCatching { CaStore.fingerprint(context) }.getOrDefault("No disponible")
            rootAvailable = runCatching {
                val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                process.waitFor() == 0
            }.getOrDefault(false)
        }
    }
    LaunchedEffect(Unit) {
        if (saved == null) {
            val restored = withContext(Dispatchers.IO) { ChannelStore.load(context) }
            if (restored != null) {
                sourceName = restored.first
                listHeader = restored.second.header
                channels = restored.second.channels
            }
        }
        storageLoaded = true
    }
    LaunchedEffect(channels, sourceName, listHeader, storageLoaded) {
        if (!storageLoaded) return@LaunchedEffect
        if (channels.isEmpty() && sourceName == "Ninguna lista cargada") return@LaunchedEffect
        try {
            withContext(saveDispatcher) { ChannelStore.save(context, sourceName, Playlist(listHeader, channels)) }
        } catch (e: java.io.IOException) { status = "No se pudo guardar la lista: ${e.message}" }
    }

    fun show(playlist: Playlist, name: String) {
        channels = playlist.channels
        listHeader = playlist.header
        sourceName = name
        status = "Lista cargada: ${playlist.channels.size} canales"
    }

    fun loadText(text: String, name: String) {
        scope.launch {
            val playlist = withContext(Dispatchers.Default) { M3uParser.parsePlaylist(text, allowRelative = true) }
            if (playlist.channels.isEmpty()) status = "No se encontraron canales en el texto."
            else show(playlist, name)
        }
    }

    fun loadRemote(address: String) {
        scope.launch {
            remoteLoading = true
            status = "Consultando la dirección y comprobando si devuelve M3U o JSON de canales…"
            try {
                val loaded = withContext(Dispatchers.IO) { M3uRemoteReader.read(address, allowInsecureTls) }
                show(loaded, address.substringBefore('?').substringAfterLast('/').ifBlank { "Lista remota" })
            } catch (error: Exception) {
                status = "No se pudo leer la lista: ${error.message ?: "respuesta no válida"}"
            } finally {
                remoteLoading = false
            }
        }
    }

    fun copy(url: String) {
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("URL", url))
        Toast.makeText(context, "URL copiada", Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(incomingIntent) {
        val received = incomingIntent ?: return@LaunchedEffect
        when (received.action) {
            Intent.ACTION_SEND -> {
                val shared = received.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                when {
                    shared.startsWith("http://", true) || shared.startsWith("https://", true) -> {
                        playlistUrl = shared
                        loadRemote(shared)
                    }
                    shared.startsWith("#EXTM3U", true) || shared.contains("#EXTINF", true) -> loadText(shared, "Lista compartida")
                    shared.startsWith("m3u", true) -> {
                        val payload = shared.substringAfter(':', shared).trim()
                        if (payload.startsWith("http://", true) || payload.startsWith("https://", true)) {
                            playlistUrl = payload
                            loadRemote(payload)
                        } else loadText(payload, "Lista compartida")
                    }
                    else -> status = "El texto compartido no parece una URL ni una lista M3U."
                }
            }
            Intent.ACTION_VIEW -> {
                val uri = received.data
                if (uri != null) {
                    when (uri.scheme?.lowercase()) {
                        "content", "file" -> {
                            try {
                                val text = withContext(Dispatchers.IO) {
                                    context.contentResolver.openInputStream(uri)?.use { M3uRemoteReader.decode(it.readBytes()) }
                                        ?: throw IllegalArgumentException("No se pudo abrir el archivo recibido.")
                                }
                                val playlist = withContext(Dispatchers.Default) { M3uParser.parsePlaylist(text, allowRelative = true) }
                                if (playlist.channels.isEmpty()) status = "El archivo recibido no contiene canales M3U."
                                else show(playlist, uri.lastPathSegment ?: "Lista importada")
                            } catch (e: Exception) {
                                status = "No se pudo leer el archivo recibido: ${e.message}"
                            }
                        }
                        "http", "https" -> {
                            playlistUrl = uri.toString()
                            loadRemote(uri.toString())
                        }
                        else -> status = "Tipo de enlace no compatible."
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            captureActive = CaptureStore.isActive(context)
            captureLines = CaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100)
            proxyActive = ProxyCaptureStore.isActive(context)
            proxyLines = ProxyCaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100)
        }
    }

    // La navegación lateral desplaza a la sección correspondiente.
    LaunchedEffect(selected) {
        val target = when (selected) {
            "Inicio" -> 0
            "Listas M3U" -> 3
            "Detector" -> 4
            "Capturas" -> 7 + channels.size
            "Configuración" -> 10 + channels.size
            else -> 0
        }
        pageListState.animateScrollToItem(target.coerceAtLeast(0))
    }

    val startCaptureService: () -> Unit = {
        val serviceIntent = Intent(context, LocalCaptureVpnService::class.java)
            .setAction(LocalCaptureVpnService.ACTION_START)
            .putExtra(LocalCaptureVpnService.EXTRA_PACKAGE, targetPackage.trim())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(serviceIntent)
        else context.startService(serviceIntent)
        status = "Iniciando captura DNS… La notificación de Xuper Inspector confirmará que sigue activa al salir de esta pantalla."
    }
    val vpnPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) startCaptureService()
        else status = "Permiso VPN cancelado; no se inició la captura."
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val playlist = M3uParser.parsePlaylist(M3uRemoteReader.decode(input.readBytes()), allowRelative = true)
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                    show(playlist, name ?: uri.lastPathSegment ?: "Lista importada")
                }
            } catch (e: Exception) { status = "No se pudo leer el archivo: ${e.message}" }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(M3uParser.toM3u(channels, listHeader)) }
                status = "Lista exportada correctamente"
            } catch (e: Exception) { status = "Error al exportar: ${e.message}" }
        }
    }

    val exportJsonLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(M3uParser.toJson(channels)) }
                status = "JSON exportado: ${channels.size} canales"
            } catch (e: Exception) { status = "Error al exportar JSON: ${e.message}" }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFF36D6A0), secondary = Color(0xFF73A7FF),
        background = Color(0xFF0B111B), surface = Color(0xFF141E2B),
        onBackground = Color(0xFFEAF1F8), onSurface = Color(0xFFEAF1F8)
    )) {
        val drawerState = rememberDrawerState(if (drawer) DrawerValue.Open else DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        detail?.let { channel ->
            val info = buildString {
                appendLine("Nombre: ${channel.name}")
                appendLine("URL: ${channel.url}")
                if (channel.extinf.isNotEmpty()) appendLine("\n${channel.extinf}")
                if (channel.attributes.isNotEmpty()) appendLine("\nAtributos:")
                channel.attributes.forEach { (key, value) -> appendLine("$key=$value") }
                if (channel.options.isNotEmpty()) appendLine("\nOpciones:")
                channel.options.forEach(::appendLine)
            }
            AlertDialog(
                onDismissRequest = { detail = null },
                title = { Text("Ficha del canal") },
                text = { SelectionContainer { Text(info, Modifier.verticalScroll(rememberScrollState()), fontSize = 12.sp) } },
                confirmButton = { TextButton(onClick = { copy(channel.url) }) { Text("Copiar URL completa") } },
                dismissButton = { TextButton(onClick = { detail = null }) { Text("Cerrar") } }
            )
        }
        ModalNavigationDrawer(drawerState = drawerState, drawerContent = {
            ModalDrawerSheet {
                Text("XUPER INSPECTOR", modifier = Modifier.padding(20.dp), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                listOf("Inicio", "Listas M3U", "Detector", "Capturas", "Configuración").forEach { item ->
                    NavigationDrawerItem(label = { Text(item) }, selected = selected == item,
                        onClick = { selected = item; drawer = false }, modifier = Modifier.padding(horizontal = 10.dp))
                }
            }
        }) {
            Scaffold(topBar = {
                TopAppBar(
                    title = { Column { Text("Xuper Inspector", fontWeight = FontWeight.Bold); Text("Analizador IPTV local", fontSize = 11.sp, color = Color.LightGray) } },
                    navigationIcon = { IconButton(onClick = { drawer = true }) { Icon(Icons.Default.Menu, "Menú") } },
                    actions = { Icon(Icons.Default.Close, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(end = 18.dp)) }
                )
            }) { padding ->
                LazyColumn(state = pageListState, modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("PANEL DE EXTRACCIÓN", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text("Analiza listas y recursos que tengas autorización para inspeccionar.", fontSize = 14.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Tv, null, tint = MaterialTheme.colorScheme.primary)
                                    Text("Origen: Xuper (selección manual)", fontWeight = FontWeight.SemiBold)
                                }
                                Button(onClick = {
                                    val permissionIntent = VpnService.prepare(context)
                                    if (permissionIntent == null) startCaptureService()
                                    else vpnPermissionLauncher.launch(permissionIntent)
                                }, enabled = !captureActive, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(14.dp)) {
                                    Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text(if (captureActive) "EN PROCESO" else "INICIAR CAPTURA", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                }
                                if (captureActive) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("● CAPTURA ACTIVA EN SEGUNDO PLANO", color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        Spacer(Modifier.weight(1f))
                                        OutlinedButton(onClick = {
                                            context.startForegroundService(Intent(context, LocalCaptureVpnService::class.java).setAction(LocalCaptureVpnService.ACTION_STOP))
                                        }) { Text("DETENER") }
                                    }
                                }
                                Text("El botón no intercepta ni bloquea la conexión de la tablet.", fontSize = 11.sp, color = Color.LightGray)
                            }
                        }
                    }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            StatCard("CANALES", channels.size.toString(), Modifier.weight(1f))
                            StatCard("FAVORITOS", channels.count { it.favorite }.toString(), Modifier.weight(1f))
                        }
                    }
                    item {
                        Text("HERRAMIENTAS", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FolderOpen, null); Spacer(Modifier.width(5.dp)); Text("Importar") }
                            OutlinedButton(onClick = { exportLauncher.launch("xuper_inspector.m3u") }, modifier = Modifier.weight(1f), enabled = channels.isNotEmpty()) { Icon(Icons.Default.Save, null); Spacer(Modifier.width(5.dp)); Text("Exportar") }
                        }
                        OutlinedButton(onClick = { exportJsonLauncher.launch("xuper_inspector_canales.json") },
                            modifier = Modifier.fillMaxWidth(), enabled = channels.isNotEmpty()) {
                            Icon(Icons.Default.DataObject, null); Spacer(Modifier.width(6.dp)); Text("EXPORTAR CANALES A JSON")
                        }
                    }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("LEER LISTA DESDE INTERNET", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Admite enlaces HTTP y HTTPS que devuelvan M3U directamente, incluidos endpoints .php cuando su respuesta sea una lista.", fontSize = 12.sp, color = Color.LightGray)
                                OutlinedTextField(
                                    value = playlistUrl,
                                    onValueChange = { playlistUrl = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text("URL de lista M3U / PHP") },
                                    placeholder = { Text("http://servidor:8080/get.php?username=...&password=...&type=m3u_plus") },
                                    singleLine = true
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = allowInsecureTls,
                                        onCheckedChange = {
                                            allowInsecureTls = it
                                            tlsPreferences.edit().putBoolean("allow_insecure_tls", it).apply()
                                        }
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text("Aceptar certificado no válido (paneles con HTTPS roto)", fontSize = 12.sp)
                                        Text("Al activarlo se pierde la validación de identidad del servidor.", fontSize = 10.sp, color = Color(0xFFFFC978))
                                    }
                                }
                                Button(
                                    onClick = { loadRemote(playlistUrl) },
                                    enabled = !remoteLoading && playlistUrl.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(if (remoteLoading) "LEYENDO…" else "LEER LISTA")
                                }
                                OutlinedTextField(value = pastedText, onValueChange = { pastedText = it },
                                    modifier = Modifier.fillMaxWidth(), label = { Text("Pegar lista M3U") },
                                    minLines = 3, maxLines = 8)
                                OutlinedButton(onClick = { loadText(pastedText, "Texto pegado") },
                                    enabled = pastedText.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("LEER TEXTO") }
                                OutlinedButton(onClick = {
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                                    if (text.isNullOrBlank()) status = "El portapapeles está vacío."
                                    else loadText(text, "Portapapeles")
                                }, modifier = Modifier.fillMaxWidth()) { Text("Pegar del portapapeles") }
                            }
                        }
                    }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("INSPECCIONAR RESPUESTA PHP / JSON", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Pega una URL HTTPS autorizada que devuelva JSON. Xuper buscará listas de canales y campos habituales de nombre, categoría, logo y URL.", fontSize = 12.sp, color = Color.LightGray)
                                OutlinedTextField(value = jsonApiUrl, onValueChange = { jsonApiUrl = it },
                                    modifier = Modifier.fillMaxWidth(), label = { Text("URL completa del endpoint PHP / JSON") },
                                    placeholder = { Text("https://servidor/api/canales.php") }, singleLine = true)
                                Button(onClick = {
                                    scope.launch {
                                        remoteLoading = true
                                        status = "Consultando endpoint PHP/JSON autorizado…"
                                        try {
                                            val loaded = withContext(Dispatchers.IO) { JsonApiReader.read(jsonApiUrl) }
                                            channels = loaded
                                            listHeader = "#EXTM3U"
                                            sourceName = jsonApiUrl.substringBefore('?').substringAfterLast('/').ifBlank { "API JSON" }
                                            status = "Respuesta JSON analizada: ${loaded.size} canales reconocidos."
                                        } catch (error: Exception) {
                                            status = "No se pudo analizar el endpoint: ${error.message ?: "respuesta no compatible"}"
                                        } finally { remoteLoading = false }
                                    }
                                }, enabled = !remoteLoading && jsonApiUrl.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                                    Text(if (remoteLoading) "ANALIZANDO…" else "ANALIZAR JSON Y EXTRAER CANALES")
                                }
                            }
                        }
                    }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("IMPORTAR DESDE API IPTV", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Para cuentas y servidores Xtream compatibles. Introduce los datos de una suscripción que estés autorizado a utilizar.", fontSize = 12.sp, color = Color.LightGray)
                                OutlinedTextField(value = xtreamServer, onValueChange = { xtreamServer = it }, modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Servidor (dominio y puerto)") }, placeholder = { Text("https://servidor:8080") }, singleLine = true)
                                OutlinedTextField(value = xtreamUsername, onValueChange = { xtreamUsername = it }, modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Usuario") }, singleLine = true)
                                OutlinedTextField(value = xtreamPassword, onValueChange = { xtreamPassword = it }, modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Contraseña") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = allowInsecureXtream, onCheckedChange = { allowInsecureXtream = it })
                                    Text("Permitir HTTP sin cifrar (menos seguro)", fontSize = 12.sp, color = Color(0xFFFFC978))
                                }
                                Button(onClick = {
                                    scope.launch {
                                        remoteLoading = true
                                        status = "Consultando API IPTV y obteniendo categorías y canales…"
                                        try {
                                            withContext(Dispatchers.IO) {
                                                XtreamCredentialStore.save(context, SavedXtreamCredentials(
                                                    server = xtreamServer.trim(),
                                                    username = xtreamUsername.trim(),
                                                    password = xtreamPassword,
                                                    allowInsecureHttp = allowInsecureXtream
                                                ))
                                            }
                                            val loaded = withContext(Dispatchers.IO) {
                                                XtreamApiReader.read(xtreamServer, xtreamUsername, xtreamPassword, allowInsecureXtream)
                                            }
                                            channels = loaded
                                            listHeader = "#EXTM3U"
                                            sourceName = "API IPTV · ${loaded.size} canales"
                                            status = "API leída correctamente: ${loaded.size} canales. Ya puedes exportar la lista M3U."
                                        } catch (error: Exception) {
                                            status = "No se pudo leer la API: ${error.message ?: "respuesta no válida"}"
                                        } finally {
                                            remoteLoading = false
                                        }
                                    }
                                }, enabled = !remoteLoading && xtreamServer.isNotBlank() && xtreamUsername.isNotBlank() && xtreamPassword.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(if (remoteLoading) "CONECTANDO…" else "OBTENER CANALES")
                                }
                                Text("Xuper recordará estos datos cifrados en este dispositivo después de la primera conexión. No se guardan en GitHub.", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                                OutlinedButton(onClick = {
                                    XtreamCredentialStore.clear(context)
                                    xtreamUsername = ""
                                    xtreamPassword = ""
                                    status = "Credenciales guardadas eliminadas de este dispositivo."
                                }, modifier = Modifier.fillMaxWidth()) { Text("BORRAR CREDENCIALES GUARDADAS") }
                                Text("Nota: este servidor usa HTTP; usuario y contraseña viajan sin cifrar. Si el proveedor ofrece HTTPS, úsalo.", fontSize = 11.sp, color = Color(0xFFFFC978))
                            }
                        }
                    }
                    item {
                        Text("LISTA ACTUAL", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Text(sourceName, fontSize = 12.sp, color = Color.LightGray)
                        OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("Buscar canal o grupo") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
                    }
                    items(channels.filter { it.name.contains(query, true) || it.group.contains(query, true) }) { channel ->
                        var expanded by remember(channel.url, channel.name) { mutableStateOf(false) }
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(12.dp)) {
                                Text(channel.name, fontWeight = FontWeight.SemiBold)
                                if (channel.group.isNotBlank()) Text(channel.group, color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
                                SelectionContainer {
                                    Text(channel.url, color = Color.LightGray, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                                        softWrap = expanded,
                                        modifier = if (expanded) Modifier.fillMaxWidth() else Modifier.horizontalScroll(rememberScrollState()))
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Contraer" else "Expandir") }
                                    TextButton(onClick = { detail = channel }) { Text("Ficha del canal") }
                                    Spacer(Modifier.weight(1f))
                                    IconButton(onClick = { channels = channels.map { if (it == channel) it.copy(favorite = !it.favorite) else it } }) {
                                        Icon(if (channel.favorite) Icons.Default.Star else Icons.Default.StarBorder, "Favorito", tint = MaterialTheme.colorScheme.primary)
                                    }
                                    IconButton(onClick = { copy(channel.url) }) { Icon(Icons.Default.ContentCopy, "Copiar URL") }
                                }
                            }
                        }
                    }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                Text("INSPECCIÓN HTTP POR PROXY LOCAL", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Modo experimental para aplicaciones que respetan el proxy Wi-Fi de Android. En HTTP sin cifrar puede registrar la URL completa y el método. En HTTPS solo se ve CONNECT (servidor y puerto); la ruta y el respuesta siguen cifradas.", fontSize = 12.sp, color = Color.LightGray)
                                Text("Pasos: inicia el proxy; ve a Ajustes > Wi-Fi > tu red > Proxy > Manual; coloca servidor 127.0.0.1 y puerto 8888; vuelve a la aplicación que tengas autorización para inspeccionar.", fontSize = 12.sp, color = Color(0xFFFFC978))
                                Divider(color = Color.DarkGray)
                                Text("CERTIFICADO PARA HTTPS", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Para leer rutas HTTPS en aplicaciones propias de prueba, estas deben confiar expresamente en la CA instalada. La instalación no garantiza compatibilidad con aplicaciones de terceros.", fontSize = 12.sp, color = Color.LightGray)
                                Text("Fingerprint SHA-256: $caFingerprint", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color.LightGray, modifier = Modifier.clickable { copy(caFingerprint) })
                                Button(onClick = {
                                    try {
                                        context.startActivity(CaStore.installIntent(context))
                                        status = "Android abrió la instalación de Xuper Inspector CA. Sigue las instrucciones del sistema."
                                    } catch (e: Exception) {
                                        status = "No se pudo abrir la instalación del certificado: ${e.message}"
                                    }
                                }, modifier = Modifier.fillMaxWidth()) { Text("INSTALAR CERTIFICADO") }
                                if (rootAvailable) {
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            status = "Instalando certificado en el almacén del sistema…"
                                            val installed = withContext(Dispatchers.IO) { CaStore.installToSystem(context) }
                                            status = if (installed) "Certificado instalado en el sistema. Puede ser necesario reiniciar." else "No se pudo instalar el certificado del sistema."
                                        }
                                    }, modifier = Modifier.fillMaxWidth()) { Text("INSTALAR EN EL SISTEMA (root)") }
                                }
                                Text("Android puede solicitar PIN o huella. El certificado aparecerá como “Xuper Inspector CA” en Certificados de usuario. Si la aplicación destino no confía en certificados de usuario, la conexión puede fallar; el proxy actual mantiene HTTPS en modo passthrough.", fontSize = 11.sp, color = Color(0xFFFFC978))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        context.startForegroundService(Intent(context, LocalHttpProxyService::class.java).setAction(LocalHttpProxyService.ACTION_START))
                                        status = "Iniciando proxy. Configura el proxy Wi-Fi en 127.0.0.1:8888."
                                    }, enabled = !proxyActive, modifier = Modifier.weight(1f)) { Text(if (proxyActive) "PROXY ACTIVO" else "INICIAR PROXY") }
                                    OutlinedButton(onClick = {
                                        context.startService(Intent(context, LocalHttpProxyService::class.java).setAction(LocalHttpProxyService.ACTION_STOP))
                                        status = "Deteniendo proxy local."
                                    }, enabled = proxyActive, modifier = Modifier.weight(1f)) { Text("DETENER") }
                                }
                                Text(if (proxyActive) "● Proxy escuchando en 127.0.0.1:8888" else "○ Proxy detenido",
                                    fontSize = 12.sp, color = if (proxyActive) MaterialTheme.colorScheme.primary else Color.LightGray)
                                CertificadoHttpsCard(context)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { proxyLines = ProxyCaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100) }) { Text("Actualizar") }
                                    TextButton(onClick = {
                                        if (ProxyCaptureStore.read(context).isBlank()) status = "Todavía no hay registros del proxy."
                                        else {
                                            val send = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_TEXT, ProxyCaptureStore.read(context))
                                            context.startActivity(Intent.createChooser(send, "Exportar registros del proxy"))
                                        }
                                    }) { Text("Exportar JSON") }
                                    TextButton(onClick = {
                                        ProxyCaptureStore.clear(context)
                                        proxyLines = emptyList()
                                        status = "Registros del proxy borrados."
                                    }) { Text("Borrar") }
                                }
                                Text(proxyLines.takeLast(12).joinToString("\n"), fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace, color = Color.LightGray)
                            }
                        }
                    }
                    item {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            shape = RoundedCornerShape(18.dp)) {
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("CAPTURA DNS LOCAL", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                                Text("Registra dominios consultados por DNS tradicional y reenvía las consultas al DNS actual del dispositivo. El resto del tráfico continúa por la conexión normal. Si DNS privado/DoT u otra VPN están activos, la captura se cancela para respetar esa configuración.",
                                    fontSize = 12.sp, color = Color.LightGray)
                                OutlinedTextField(
                                    value = targetPackage,
                                    onValueChange = { targetPackage = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text("Paquete de Xuper (opcional)") },
                                    placeholder = { Text("vacío = todas las aplicaciones") },
                                    singleLine = true
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = {
                                        val permissionIntent = VpnService.prepare(context)
                                        if (permissionIntent == null) startCaptureService()
                                        else vpnPermissionLauncher.launch(permissionIntent)
                                    }, enabled = !captureActive, modifier = Modifier.weight(1f)) { Text(if (captureActive) "En proceso" else "Iniciar") }
                                    OutlinedButton(onClick = {
                                        context.startForegroundService(Intent(context, LocalCaptureVpnService::class.java)
                                            .setAction(LocalCaptureVpnService.ACTION_STOP))
                                        status = "Detención solicitada."
                                    }, enabled = captureActive, modifier = Modifier.weight(1f)) { Text("Detener") }
                                }
                                Text(if (captureActive) "● Captura activa · puedes salir y abrir Xuper" else "○ Captura detenida",
                                    fontSize = 12.sp,
                                    color = if (captureActive) MaterialTheme.colorScheme.primary else Color.LightGray)
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = {
                                        captureLines = CaptureStore.read(context).lines().filter { it.isNotBlank() }.takeLast(100)
                                    }) { Text("Actualizar") }
                                    TextButton(onClick = {
                                        if (CaptureStore.read(context).isBlank()) status = "Todavía no hay registros para exportar."
                                        else {
                                            val send = Intent(Intent.ACTION_SEND).setType("application/json").putExtra(Intent.EXTRA_TEXT, CaptureStore.asJson(context))
                                            context.startActivity(Intent.createChooser(send, "Exportar captura JSON"))
                                        }
                                    }) { Text("JSON") }
                                    TextButton(onClick = {
                                        if (CaptureStore.read(context).isBlank()) status = "Todavía no hay registros para exportar."
                                        else {
                                            val send = Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_TEXT, CaptureStore.asCsv(context))
                                            context.startActivity(Intent.createChooser(send, "Exportar captura CSV"))
                                        }
                                    }) { Text("CSV") }
                                    TextButton(onClick = {
                                        if (CaptureStore.read(context).isBlank()) status = "Todavía no hay registros para exportar."
                                        else {
                                            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, CaptureStore.asText(context))
                                            context.startActivity(Intent.createChooser(send, "Exportar captura TXT"))
                                        }
                                    }) { Text("TXT") }
                                }
                                Text(captureLines.takeLast(10).joinToString("\n"), fontSize = 10.sp,
                                    fontFamily = FontFamily.Monospace, color = Color.LightGray)
                                OutlinedButton(onClick = {
                                    CaptureStore.clear(context)
                                    captureLines = emptyList()
                                    status = "Registro local borrado."
                                }, modifier = Modifier.fillMaxWidth()) { Text("Borrar registro") }
                            }
                        }
                    }
                    item {
                        Text("ESTADO", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text(status, fontSize = 12.sp, color = Color.LightGray)
                    }
                    item {
                        Text("La captura actual registra DNS tradicional (UDP/53) y reenvía las consultas al DNS que ya utiliza Android. No captura DoH/DoT, no descifra HTTPS/TLS ni accede a cuerpos cifrados. No elude DRM, autenticación ni certificate pinning.", fontSize = 11.sp, color = Color(0xFFFFC978))
                    }
                }
            }
        }
    }
}

@Composable
fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color(0xFF141E2B))) {
        Column(Modifier.padding(14.dp)) {
            Text(value, fontSize = 25.sp, fontWeight = FontWeight.Bold)
            Text(label, fontSize = 10.sp, color = Color.LightGray)
        }
    }
}

@Composable
fun CertificadoHttpsCard(context: Context) {
    val scope = rememberCoroutineScope()
    var fingerprint by remember { mutableStateOf<String?>(null) }
    var hasRoot by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        fingerprint = runCatching { CaStore.fingerprint(context) }.getOrNull()
        hasRoot = withContext(Dispatchers.IO) {
            runCatching { Runtime.getRuntime().exec(arrayOf("su", "-c", "id")).waitFor() == 0 }
                .getOrDefault(false)
        }
    }
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF141E2B))) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("CERTIFICADO PARA HTTPS", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text(
                "Para leer rutas HTTPS hay que instalar la CA de Xuper como certificado de usuario. Android te va a pedir PIN o huella.",
                fontSize = 12.sp, color = Color.LightGray
            )
            Button(
                onClick = {
                    runCatching { context.startActivity(CaStore.installIntent(context)) }
                        .onFailure { Toast.makeText(context, "No se pudo abrir el instalador", Toast.LENGTH_LONG).show() }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("INSTALAR CERTIFICADO") }
            if (hasRoot) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { CaStore.installToSystem(context) }
                            Toast.makeText(
                                context,
                                if (ok) "Instalado en el sistema. Reiniciá el equipo." else "Falló la instalación con root",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("INSTALAR EN EL SISTEMA (root)") }
            }
            fingerprint?.let {
                Text("SHA-256: $it", fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = Color.LightGray)
            }
            Text(
                "Si la app destino no confía en certificados de usuario verás PINNING en el registro y seguirá en passthrough.",
                fontSize = 11.sp, color = Color(0xFFFFC978)
            )
        }
    }
}


fun parseM3u(input: String): List<Channel> = M3uParser.parse(input)

fun toM3u(channels: List<Channel>): String = M3uParser.toM3u(channels)
