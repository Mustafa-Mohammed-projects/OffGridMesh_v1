package com.offgrid.mesh.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.offgrid.mesh.R
import com.offgrid.mesh.UiEvent
import com.offgrid.mesh.crypto.Ephemeral
import com.offgrid.mesh.crypto.hexToBytes
import com.offgrid.mesh.data.Kind
import com.offgrid.mesh.data.Status
import com.offgrid.mesh.net.Discovered
import com.offgrid.mesh.net.LinkKind
import com.offgrid.mesh.net.Medium
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Screen {
    data object Home : Screen
    data object Identity : Screen
    data class Chat(val peerId: String, val name: String) : Screen
}

@Composable
fun AppRoot(vm: MainViewModel, permsGranted: Boolean, onRequestPerms: () -> Unit, screen: Screen, onNavigate: (Screen) -> Unit) {
    val ctx = LocalContext.current
    LaunchedEffect(Unit) {
        vm.c.events.collect {
            val res = when (it) {
                UiEvent.KEY_CHANGED -> R.string.key_changed
                UiEvent.FILE_TOO_BIG -> R.string.file_too_big
                UiEvent.NEED_DIRECT -> R.string.need_direct
                UiEvent.BLE_NO_FILES -> R.string.ble_file_note
                UiEvent.NO_KEY -> R.string.no_key
            }
            Toast.makeText(ctx, res, Toast.LENGTH_LONG).show()
        }
    }
    when (screen) {
        Screen.Home -> HomeScreen(vm, permsGranted, onRequestPerms, onNavigate)
        Screen.Identity -> IdentityScreen(vm) { onNavigate(Screen.Home) }
        is Screen.Chat -> ChatScreen(vm, screen.peerId, screen.name) { onNavigate(Screen.Home) }
    }
}

// ============================================================================ HOME
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel, permsGranted: Boolean, onRequestPerms: () -> Unit, nav: (Screen) -> Unit) {
    val live by vm.live.collectAsStateWithLifecycle()
    val found by vm.discovered.collectAsStateWithLifecycle()
    val bridge by vm.bridge.collectAsStateWithLifecycle()
    val saved by vm.peers.collectAsStateWithLifecycle(initialValue = emptyList())

    val liveIds = live.map { it.idHex }.toSet()
    val shownFound = found.filter { d -> d.idHex == null || (d.idHex !in liveIds && liveIds.none { it.startsWith(d.idHex) }) }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.home_title)) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                actions = {
                    IconButton(onClick = vm::rescan) { Icon(Icons.Default.Search, stringResource(R.string.scan)) }
                    IconButton(onClick = { nav(Screen.Identity) }) { Icon(Icons.Default.QrCode, stringResource(R.string.my_id)) }
                },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { BridgeCard(bridge, vm::setBridge) }
            if (!permsGranted) item {
                Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, Ogm.Coral)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.perm_needed), Modifier.weight(1f), fontSize = 14.sp)
                        FilledTonalButton(onClick = onRequestPerms) { Text(stringResource(R.string.grant)) }
                    }
                }
            }
            if (live.isNotEmpty()) item { SectionTitle(stringResource(R.string.connected)) }
            items(live, key = { "l" + it.idHex }) { p ->
                PeerCard(
                    p.name, (if (p.direct) transportLabel(p.kind) else stringResource(R.string.bridge)) + " · " + p.idHex.take(8),
                    if (p.direct) Ogm.Emerald else Ogm.Amber,
                ) { nav(Screen.Chat(p.idHex, p.name)) }
            }
            if (shownFound.isNotEmpty()) item { SectionTitle(stringResource(R.string.discovered)) }
            items(shownFound, key = { it.key }) { d -> DiscoveredCard(d) { vm.connect(d) } }

            val offline = saved.filter { it.id !in liveIds }
            if (offline.isNotEmpty()) item { SectionTitle(stringResource(R.string.saved_contacts)) }
            items(offline, key = { "s" + it.id }) { p ->
                PeerCard(p.name, stringResource(R.string.offline) + " · " + p.id.take(8), MaterialTheme.colorScheme.outline,
                    trailing = { IconButton(onClick = { vm.forget(p.id) }) { Icon(Icons.Default.Delete, stringResource(R.string.forget), tint = Ogm.Coral) } }
                ) { nav(Screen.Chat(p.id, p.name)) }
            }
            if (live.isEmpty() && shownFound.isEmpty() && offline.isEmpty()) item {
                Text(stringResource(R.string.no_peers), color = Ogm.TextLo, modifier = Modifier.padding(24.dp))
            }
            item { Spacer(Modifier.size(24.dp)) }
        }
    }
}

@Composable private fun transportLabel(k: LinkKind?) = when (k) {
    LinkKind.BLE -> "BLE"
    LinkKind.TCP -> "Wi-Fi"
    null -> ""
}

@Composable
private fun SectionTitle(t: String) =
    Text(t, color = Ogm.TextLo, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, start = 4.dp))

@Composable
private fun BridgeCard(on: Boolean, onChange: (Boolean) -> Unit) {
    val border by animateColorAsState(if (on) Ogm.Amber else Color.Transparent, label = "bridge")
    Card(
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.5.dp, border),
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.bridge), fontSize = 16.sp, color = if (on) Ogm.Amber else Ogm.TextHi)
                Text(stringResource(if (on) R.string.bridge_on else R.string.bridge_off), fontSize = 12.sp, color = Ogm.TextLo)
            }
            Switch(on, onChange, colors = SwitchDefaults.colors(checkedTrackColor = Ogm.Amber, checkedThumbColor = Ogm.Charcoal))
        }
    }
}

@Composable
private fun PeerCard(title: String, sub: String, dot: Color, trailing: @Composable (() -> Unit)? = null, onClick: () -> Unit) {
    Card(
        onClick = onClick, shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(dot))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(title, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, fontSize = 12.sp, color = Ogm.TextLo)
            }
            trailing?.invoke() ?: Icon(Icons.Default.Person, null, tint = Ogm.TextLo)
        }
    }
}

@Composable
private fun DiscoveredCard(d: Discovered, onConnect: () -> Unit) {
    Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(if (d.medium == Medium.BLE) Icons.Default.Bluetooth else Icons.Default.Wifi, null, tint = Ogm.TextLo)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text(d.name, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    when (d.medium) { Medium.LAN -> "LAN / Hotspot"; Medium.WIFI_DIRECT -> "Wi-Fi Direct"; Medium.BLE -> "BLE ${d.rssi ?: ""} dBm" },
                    fontSize = 12.sp, color = Ogm.TextLo,
                )
            }
            FilledTonalButton(onClick = onConnect) { Text(stringResource(R.string.connect)) }
        }
    }
}

// ============================================================================ CHAT
private val SECS = listOf(10 to R.string.t_10s, 60 to R.string.t_1m, 3600 to R.string.t_1h)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: MainViewModel, peerId: String, name: String, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val msgFlow = remember(peerId) { vm.messages(peerId) }
    val msgs by msgFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val transfers by vm.transfers.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val isLive = live.any { it.idHex == peerId }

    var text by remember { mutableStateOf("") }
    var mode by remember { mutableIntStateOf(Ephemeral.NONE) }
    var secs by remember { mutableIntStateOf(60) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val listState = rememberLazyListState()

    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    LaunchedEffect(msgs.size) { vm.markRead(peerId); if (msgs.isNotEmpty()) listState.animateScrollToItem(msgs.size - 1) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) vm.sendFile(peerId, uri, mode, secs)
    }

    fun open(m: UiMsg) {
        val fid = m.fileId ?: return
        scope.launch {
            val f = withContext(Dispatchers.IO) { vm.c.store.decryptToCache(fid, fid.hexToBytes(), m.text) }
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, m.mime ?: "*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: ActivityNotFoundException) {}
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(if (isLive) Ogm.Emerald else MaterialTheme.colorScheme.outline))
                        Text(name, Modifier.padding(start = 10.dp))
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().imePadding().padding(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(mode == Ephemeral.NONE, { mode = Ephemeral.NONE }, { Text(stringResource(R.string.normal_mode)) })
                    FilterChip(mode != Ephemeral.NONE, { if (mode == Ephemeral.NONE) mode = Ephemeral.AFTER_SEND },
                        { Text(stringResource(R.string.ephemeral_mode)) })
                }
                if (mode != Ephemeral.NONE) Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(mode == Ephemeral.AFTER_SEND, { mode = Ephemeral.AFTER_SEND }, { Text(stringResource(R.string.after_send)) })
                    FilterChip(mode == Ephemeral.AFTER_READ, { mode = Ephemeral.AFTER_READ }, { Text(stringResource(R.string.after_read)) })
                    SECS.forEach { (s, label) -> FilterChip(secs == s, { secs = s }, { Text(stringResource(label)) }) }
                }
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { picker.launch("*/*") }) { Icon(Icons.Default.AttachFile, stringResource(R.string.attach)) }
                    OutlinedTextField(
                        text, { text = it }, Modifier.weight(1f), shape = RoundedCornerShape(24.dp), maxLines = 4,
                        placeholder = { Text(stringResource(R.string.type_message)) },
                    )
                    IconButton(onClick = { vm.send(peerId, text, mode, secs); text = "" }) {
                        Icon(Icons.AutoMirrored.Filled.Send, stringResource(R.string.send),
                            tint = if (mode == Ephemeral.NONE) Ogm.Emerald else Ogm.Coral)
                    }
                }
            }
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp),
            state = listState, verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(msgs, key = { it.id }) { m -> Bubble(m, now, m.fileId?.let { transfers[it] }?.let { it.done.toFloat() / it.total.coerceAtLeast(1) }) { open(m) } }
        }
    }
}

@Composable
private fun Bubble(m: UiMsg, now: Long, progress: Float?, onOpen: () -> Unit) {
    val ephemeral = m.ephMode != Ephemeral.NONE
    val shape = RoundedCornerShape(
        topStart = 22.dp, topEnd = 22.dp,
        bottomStart = if (m.outgoing) 22.dp else 6.dp, bottomEnd = if (m.outgoing) 6.dp else 22.dp,
    )
    Box(Modifier.fillMaxWidth(), contentAlignment = if (m.outgoing) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            shape = shape, modifier = Modifier.widthIn(max = 300.dp),
            color = if (m.outgoing) Color(0xFF123B31) else MaterialTheme.colorScheme.surfaceVariant,
            border = if (ephemeral) BorderStroke(1.5.dp, Ogm.Coral) else null,
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (m.kind == Kind.FILE) {
                    Text("📎 ${m.text}", fontSize = 15.sp)
                    Text("%.1f MB".format(m.size / 1048576.0), fontSize = 11.sp, color = Ogm.TextLo)
                    if (progress != null) LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(top = 6.dp), color = Ogm.Emerald)
                    else if (m.status != Status.FAILED && m.fileId != null) TextButton(onClick = onOpen) { Text(stringResource(R.string.open)) }
                } else Text(m.text, fontSize = 15.sp)

                Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (m.outgoing) Text(
                        stringResource(when (m.status) { Status.PENDING -> R.string.pending; Status.FAILED -> R.string.failed; else -> R.string.sent }),
                        fontSize = 10.sp, color = if (m.status == Status.FAILED) Ogm.Coral else Ogm.TextLo,
                    )
                    if (ephemeral) Text(
                        m.expireAt?.let { "⏱ ${((it - now) / 1000).coerceAtLeast(0)}s" } ?: "⏱ ${stringResource(R.string.after_read)}",
                        fontSize = 10.sp, color = Ogm.Coral,
                    )
                }
            }
        }
    }
}

// ============================================================================ IDENTITY
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun IdentityScreen(vm: MainViewModel, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(vm.c.me.name) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.my_id)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back)) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(name, { name = it }, Modifier.weight(1f), shape = RoundedCornerShape(20.dp), singleLine = true,
                    label = { Text(stringResource(R.string.device_name)) })
                TextButton(onClick = { vm.rename(name) }) { Text(stringResource(R.string.save)) }
            }
            QrCode(vm.c.qrPayload, Modifier.size(230.dp))
            Text(vm.c.me.shortId, fontSize = 22.sp, color = Ogm.Emerald, fontFamily = FontFamily.Monospace)
            InfoBlock(stringResource(R.string.device_id), vm.c.me.idHex)
            InfoBlock(stringResource(R.string.fingerprint), vm.c.fingerprint)
            InfoBlock("Crypto", vm.c.cryptoId)
            Button(onClick = {
                ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, vm.c.qrPayload), null))
            }) {
                Icon(Icons.Default.Share, null); Spacer(Modifier.size(8.dp)); Text(stringResource(R.string.share))
            }
        }
    }
}

@Composable
private fun InfoBlock(label: String, value: String) {
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp)) {
            Text(label, fontSize = 11.sp, color = Ogm.TextLo)
            Text(value, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}
