package com.xuper.inspector

import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

data class Channel(val name: String, val url: String, val group: String = "", val logo: String = "", val favorite: Boolean = false)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { XuperInspectorApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XuperInspectorApp() {
    val context = LocalContext.current
    var channels by remember { mutableStateOf(listOf<Channel>()) }
    var sourceName by remember { mutableStateOf("Ninguna lista cargada") }
    var query by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Listo para analizar archivos locales") }
    var selected by remember { mutableStateOf("Inicio") }
    var drawer by remember { mutableStateOf(false) }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    channels = parseM3u(reader.readText())
                    sourceName = uri.lastPathSegment ?: "Lista importada"
                    status = "Importación completada: ${channels.size} canales"
                }
            } catch (e: Exception) { status = "No se pudo leer el archivo: ${e.message}" }
        }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(toM3u(channels)) }
                status = "Lista exportada correctamente"
            } catch (e: Exception) { status = "Error al exportar: ${e.message}" }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Color(0xFF36D6A0), secondary = Color(0xFF73A7FF),
        background = Color(0xFF0B111B), surface = Color(0xFF141E2B),
        onBackground = Color(0xFFEAF1F8), onSurface = Color(0xFFEAF1F8)
    )) {
        val drawerState = rememberDrawerState(if (drawer) DrawerValue.Open else DrawerValue.Closed)
        val scope = rememberCoroutineScope()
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
                LazyColumn(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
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
                                    status = "La extracción directa desde Xuper no está habilitada: el tráfico HTTPS no revela el contenido de las listas. Importa un archivo M3U o un registro de texto autorizado."
                                    Toast.makeText(context, "La extracción directa desde Xuper requiere un capturador VPN con reenvío seguro.", Toast.LENGTH_LONG).show()
                                }, modifier = Modifier.fillMaxWidth().height(58.dp), shape = RoundedCornerShape(14.dp)) {
                                    Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text("EXTRAER", fontWeight = FontWeight.Bold, fontSize = 17.sp)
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
                    }
                    item {
                        Text("LISTA ACTUAL", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Text(sourceName, fontSize = 12.sp, color = Color.LightGray)
                        OutlinedTextField(value = query, onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(), placeholder = { Text("Buscar canal o grupo") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
                    }
                    items(channels.filter { it.name.contains(query, true) || it.group.contains(query, true) }) { channel ->
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(channel.name, fontWeight = FontWeight.SemiBold)
                                    if (channel.group.isNotBlank()) Text(channel.group, color = MaterialTheme.colorScheme.primary, fontSize = 11.sp)
                                    Text(channel.url, color = Color.LightGray, fontSize = 10.sp, maxLines = 2)
                                }
                                IconButton(onClick = { channels = channels.map { if (it == channel) it.copy(favorite = !it.favorite) else it } }) {
                                    Icon(if (channel.favorite) Icons.Default.Star else Icons.Default.StarBorder, "Favorito", tint = MaterialTheme.colorScheme.primary)
                                }
                                IconButton(onClick = { android.content.ClipData.newPlainText("URL", channel.url).also { clip -> (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(clip) }; Toast.makeText(context, "URL copiada", Toast.LENGTH_SHORT).show() }) {
                                    Icon(Icons.Default.ContentCopy, "Copiar URL")
                                }
                            }
                        }
                    }
                    item {
                        Text("ESTADO", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                        Text(status, fontSize = 12.sp, color = Color.LightGray)
                    }
                    item {
                        Text("Aviso: esta versión administra archivos M3U locales. No descifra HTTPS, no elude DRM/autenticación y todavía no incluye captura VPN ni importación PCAP.", fontSize = 11.sp, color = Color(0xFFFFC978))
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

fun parseM3u(input: String): List<Channel> {
    val result = mutableListOf<Channel>()
    var name = ""
    var group = ""
    var logo = ""
    input.lineSequence().forEach { raw ->
        val line = raw.trim()
        if (line.startsWith("#EXTINF", true)) {
            name = line.substringAfterLast(',', "Canal sin nombre").trim().ifBlank { "Canal sin nombre" }
            group = Regex("""group-title=["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1).orEmpty()
            logo = Regex("""tvg-logo=["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1).orEmpty()
        } else if (line.isNotEmpty() && !line.startsWith("#") && (line.startsWith("http://", true) || line.startsWith("https://", true))) {
            result += Channel(name.ifBlank { line.substringAfterLast('/').ifBlank { "Stream" } }, line, group, logo)
            name = ""; group = ""; logo = ""
        }
    }
    return result
}

fun toM3u(channels: List<Channel>): String = buildString {
    appendLine("#EXTM3U")
    channels.forEach { c ->
        append("#EXTINF:-1")
        if (c.logo.isNotBlank()) append(" tvg-logo=\"${c.logo}\"")
        if (c.group.isNotBlank()) append(" group-title=\"${c.group}\"")
        appendLine(",${c.name}")
        appendLine(c.url)
    }
}
