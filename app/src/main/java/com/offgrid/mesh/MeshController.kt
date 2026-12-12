package com.offgrid.mesh

import android.content.Context
import android.net.Uri
import androidx.room.Room
import com.offgrid.mesh.crypto.DeviceIdentityManager
import com.offgrid.mesh.crypto.Envelope
import com.offgrid.mesh.crypto.Ephemeral
import com.offgrid.mesh.crypto.MsgPayload
import com.offgrid.mesh.crypto.PostQuantumCryptoEngine
import com.offgrid.mesh.crypto.VaultKeys
import com.offgrid.mesh.crypto.WireReader
import com.offgrid.mesh.crypto.WireWriter
import com.offgrid.mesh.crypto.hexToBytes
import com.offgrid.mesh.crypto.toHex
import com.offgrid.mesh.data.AttachmentStore
import com.offgrid.mesh.data.EphemeralCleaner
import com.offgrid.mesh.data.FileTooLargeException
import com.offgrid.mesh.data.Kind
import com.offgrid.mesh.data.MeshDatabase
import com.offgrid.mesh.data.MessageEntity
import com.offgrid.mesh.data.PeerEntity
import com.offgrid.mesh.data.Status
import com.offgrid.mesh.net.BridgeRelay
import com.offgrid.mesh.net.Discovered
import com.offgrid.mesh.net.DiscoveryListener
import com.offgrid.mesh.net.FileCallbacks
import com.offgrid.mesh.net.FileOffer
import com.offgrid.mesh.net.FileTransferManager
import com.offgrid.mesh.net.FrameType
import com.offgrid.mesh.net.Link
import com.offgrid.mesh.net.LinkKind
import com.offgrid.mesh.net.Medium
import com.offgrid.mesh.net.NetworkDiscoveryEngine
import com.offgrid.mesh.net.P2PTransferClient
import com.offgrid.mesh.net.P2PTransferServer
import com.offgrid.mesh.net.Progress
import com.offgrid.mesh.net.SecureSession
import com.offgrid.mesh.net.SessionListener
import com.offgrid.mesh.net.TrustPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

class LivePeer(val idHex: String, val name: String, val direct: Boolean, val kind: LinkKind?)

/** UI events: مفاتيح نصية تُترجم في الواجهة. */
enum class UiEvent { KEY_CHANGED, FILE_TOO_BIG, NEED_DIRECT, BLE_NO_FILES, NO_KEY }

/**
 * المتحكّم المركزي: يربط التشفير والجلسات والاكتشاف والجسر وقاعدة البيانات.
 */
class MeshController(private val ctx: Context) : SessionListener, TrustPolicy, DiscoveryListener, FileCallbacks {

    val crypto = PostQuantumCryptoEngine()
    private val vault = VaultKeys(ctx, crypto)
    private val idMgr = DeviceIdentityManager(ctx, vault, crypto)
    val me = idMgr.loadOrCreate()

    val db: MeshDatabase = Room.databaseBuilder(ctx, MeshDatabase::class.java, "mesh.db")
        .fallbackToDestructiveMigration().build()
    val store = AttachmentStore(ctx, vault, crypto)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleaner = EphemeralCleaner(db, store, scope)
    private val relay = BridgeRelay()
    private val files = FileTransferManager(crypto, store, this)
    private val server = P2PTransferServer(NetworkDiscoveryEngine.TCP_PORT) { startSession(it, false) }
    private val discovery = NetworkDiscoveryEngine(ctx, me, NetworkDiscoveryEngine.TCP_PORT, this)
    private val prefs = ctx.getSharedPreferences("ogm_prefs", Context.MODE_PRIVATE)

    private val sessions = ConcurrentHashMap<String, SecureSession>()
    private val announced = ConcurrentHashMap<String, Long>()       // معرّف → آخر إعلان (عبر جسر)
    private val connecting = ConcurrentHashMap.newKeySet<String>()
    private val discoveredMap = ConcurrentHashMap<String, Discovered>()

    val bridgeEnabled = MutableStateFlow(prefs.getBoolean("bridge", false))
    private val _live = MutableStateFlow<List<LivePeer>>(emptyList())
    val live = _live.asStateFlow()
    private val _discovered = MutableStateFlow<List<Discovered>>(emptyList())
    val discovered = _discovered.asStateFlow()
    private val _transfers = MutableStateFlow<Map<String, Progress>>(emptyMap())
    val transfers = _transfers.asStateFlow()
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    @Volatile private var started = false

    // ------------------------------------------------------------------ lifecycle
    fun start() {
        if (started) { discovery.rescan(); return }
        started = true
        try { server.start() } catch (_: Exception) {}
        discovery.start()
        cleaner.start()
        scope.launch {
            while (isActive) {
                delay(30_000)
                broadcastAnnounce(); pruneAnnounced(); flushPending(); pruneDiscovered()
            }
        }
    }

    /** يُستدعى بعد منح الأذونات لتفعيل الأنظمة التي فشلت سابقاً. */
    fun restartDiscovery() { discovery.stop(); discovery.start() }

    fun stop() {
        started = false
        discovery.stop(); server.stop(); cleaner.stop()
        sessions.values.forEach { it.close() }
    }

    fun rescan() = discovery.rescan()

    fun setBridge(on: Boolean) { bridgeEnabled.value = on; prefs.edit().putBoolean("bridge", on).apply(); if (on) broadcastAnnounce() }

    fun rename(name: String) { idMgr.saveName(me, name); broadcastAnnounce() }

    // ------------------------------------------------------------------ discovery
    override fun onFound(d: Discovered) {
        discoveredMap[d.key] = d
        publishDiscovered()
        val id = d.idHex
        if (d.medium == Medium.LAN && id != null && id != me.idHex && d.host != null) {
            // قاعدة كسر التعادل: صاحب المعرّف الأصغر هو من يبدأ الاتصال، فلا تتكرر الجلسات
            if (me.idHex < id) connectTcp(id, d.host, d.port)
        }
    }

    override fun onGroupOwnerReady(host: String) = connectTcp("p2p:$host", host, NetworkDiscoveryEngine.TCP_PORT, retries = 6)

    override fun onBleLink(link: Link, initiator: Boolean) = startSession(link, initiator)

    fun connect(d: Discovered) {
        when (d.medium) {
            Medium.LAN -> d.host?.let { connectTcp(d.idHex ?: d.key, it, d.port) }
            Medium.WIFI_DIRECT -> d.address?.let { discovery.connectWifiDirect(it) }
            Medium.BLE -> d.address?.let { discovery.connectBle(it) }
        }
    }

    private fun connectTcp(key: String, host: String, port: Int, retries: Int = 1) {
        if (sessions.containsKey(key) || !connecting.add(key)) return
        thread(name = "connect-$key", isDaemon = true) {
            try {
                repeat(retries) { attempt ->
                    try { startSession(P2PTransferClient.connect(host, port), true); return@thread }
                    catch (_: Exception) { if (attempt < retries - 1) Thread.sleep(1_500) }
                }
            } finally { connecting.remove(key) }
        }
    }

    private fun startSession(link: Link, initiator: Boolean) =
        SecureSession(link, me, crypto, initiator, this, this).start()

    private fun publishDiscovered() {
        _discovered.value = discoveredMap.values.sortedByDescending { it.seenAt }
    }

    private fun pruneDiscovered() {
        val cut = System.currentTimeMillis() - 60_000
        discoveredMap.entries.removeIf { it.value.seenAt < cut }
        publishDiscovered()
    }

    // ------------------------------------------------------------------ trust (TOFU + تثبيت المفتاح)
    override fun check(id: ByteArray, name: String, dsaPub: ByteArray, kemPub: ByteArray): Boolean {
        val hex = id.toHex()
        if (hex == me.idHex) return false
        return runBlocking { upsertPeer(hex, name, dsaPub, kemPub) }
    }

    private suspend fun upsertPeer(hex: String, name: String?, dsaPub: ByteArray, kemPub: ByteArray?): Boolean {
        val old = db.peers().get(hex)
        val now = System.currentTimeMillis()
        if (old != null && !old.dsaPub.contentEquals(dsaPub)) { _events.tryEmit(UiEvent.KEY_CHANGED); return false }
        db.peers().upsert(PeerEntity(hex, name ?: old?.name ?: "?", dsaPub,
            kemPub ?: old?.kemPub ?: ByteArray(0), old?.firstSeen ?: now, now))
        return true
    }

    // ------------------------------------------------------------------ session events
    override fun onEstablished(s: SecureSession): Boolean {
        synchronized(sessions) {
            val old = sessions[s.peerIdHex]
            if (old != null && old.isOpen) {
                // المكرر: نُبقي الجلسة التي معرّف مبادرها أصغر، والطرفان يحسبان القاعدة نفسها
                if (s.initiatorHex < old.initiatorHex) { sessions[s.peerIdHex] = s; old.close() } else return false
            } else sessions[s.peerIdHex] = s
        }
        refreshLive()
        try { s.sendEncrypted(FrameType.ENVELOPE, Envelope.announce(crypto, me, System.currentTimeMillis()).encode()) } catch (_: Exception) {}
        scope.launch { flushPending() }
        return true
    }

    override fun onFrame(s: SecureSession, type: Int, payload: ByteArray) {
        when (type) {
            FrameType.ENVELOPE -> handleEnvelope(s, payload)
            FrameType.FILE_OFFER, FrameType.FILE_CHUNK, FrameType.FILE_DONE, FrameType.FILE_ACK ->
                files.handleFrame(s, type, payload)
        }
    }

    override fun onClosed(s: SecureSession, reason: String?) {
        if (s.isOpen.not() && runCatching { s.peerIdHex }.isSuccess) sessions.remove(s.peerIdHex, s)
        refreshLive()
    }

    private fun refreshLive() {
        val direct = sessions.values.filter { it.isOpen }
        val list = direct.map { LivePeer(it.peerIdHex, it.peerName, true, it.link.kind) }.toMutableList()
        val now = System.currentTimeMillis()
        announced.forEach { (id, t) ->
            if (now - t < ANNOUNCE_TTL && sessions[id] == null) {
                val name = runBlocking { db.peers().get(id)?.name } ?: "?"
                list += LivePeer(id, name, false, null)
            }
        }
        _live.value = list
    }

    private fun pruneAnnounced() {
        val cut = System.currentTimeMillis() - ANNOUNCE_TTL
        announced.entries.removeIf { it.value < cut }
        refreshLive()
    }

    private fun reachable(idHex: String) = sessions[idHex]?.isOpen == true ||
        (announced[idHex] ?: 0) > System.currentTimeMillis() - ANNOUNCE_TTL

    // ------------------------------------------------------------------ envelopes in
    private fun handleEnvelope(from: SecureSession, bytes: ByteArray) {
        val env = try { Envelope.decode(bytes) } catch (_: Exception) { return }
        if (env.originHex == me.idHex) return
        if (!env.verifySignature(crypto)) return
        if (!relay.firstSeen(env.msgIdHex)) return

        runBlocking {
            val known = db.peers().get(env.originHex)
            if (known != null && !known.dsaPub.contentEquals(env.originDsaPub)) return@runBlocking   // انتحال: مفتاح مختلف
            when (env.kind) {
                Envelope.KIND_ANNOUNCE -> {
                    val r = WireReader(env.body)
                    val name = r.str(); val kem = r.bytes(4096)
                    if (upsertPeer(env.originHex, name, env.originDsaPub, kem)) {
                        announced[env.originHex] = System.currentTimeMillis()
                        refreshLive()
                        if (bridgeEnabled.value) forward(env, from)
                        flushPending()
                    }
                }
                else -> {
                    if (env.destHex == me.idHex) {
                        if (known == null) upsertPeer(env.originHex, null, env.originDsaPub, null)
                        deliver(env)
                    } else if (bridgeEnabled.value) forward(env, from)
                }
            }
        }
    }

    /** إعادة إرسال الحزمة إلى القفزة التالية (للوجهة مباشرة إن كانت متصلة، وإلا لكل الجلسات عدا المصدر). */
    private fun forward(env: Envelope, from: SecureSession) {
        val direct = sessions[env.destHex]
        val bytes = relay.prepareForward(env) ?: return
        val targets = if (env.kind != Envelope.KIND_ANNOUNCE && direct != null) listOf(direct)
        else sessions.values.filter { it !== from }
        targets.forEach { try { it.sendEncrypted(FrameType.ENVELOPE, bytes) } catch (_: Exception) {} }
    }

    private suspend fun deliver(env: Envelope) {
        val plain = try { env.open(crypto, me) } catch (_: Exception) { return }
        val now = System.currentTimeMillis()
        when (env.kind) {
            Envelope.KIND_MSG -> {
                val p = try { MsgPayload.decode(plain) } catch (_: Exception) { return }
                val expire = if (p.ephMode == Ephemeral.AFTER_SEND) now + p.ephSecs * 1000L else null
                db.messages().insert(MessageEntity(
                    env.msgIdHex, env.originHex, false, Kind.TEXT,
                    vault.encryptText(p.text, env.msgIdHex), null, 0, null,
                    now, Status.RECEIVED, p.ephMode, p.ephSecs, expire, null, null))
            }
            Envelope.KIND_READ_ACK -> {
                val r = WireReader(plain)
                val target = r.raw(16).toHex()
                val m = db.messages().get(target) ?: return
                if (m.outgoing && m.ephMode == Ephemeral.AFTER_READ && m.expireAt == null)
                    db.messages().setExpire(target, now + m.ephSecs * 1000L)
            }
        }
    }

    // ------------------------------------------------------------------ envelopes out
    private fun route(env: Envelope): Boolean {
        relay.firstSeen(env.msgIdHex)
        val bytes = env.encode()
        val direct = sessions[env.destHex]?.takeIf { it.isOpen }
        val targets = direct?.let { listOf(it) }
            ?: if (announced.containsKey(env.destHex)) sessions.values.filter { it.isOpen } else emptyList()
        var ok = false
        targets.forEach { try { it.sendEncrypted(FrameType.ENVELOPE, bytes); ok = true } catch (_: Exception) {} }
        return ok
    }

    private fun broadcastAnnounce() {
        val bytes = Envelope.announce(crypto, me, System.currentTimeMillis()).encode()
        sessions.values.forEach { try { it.sendEncrypted(FrameType.ENVELOPE, bytes) } catch (_: Exception) {} }
    }

    private suspend fun flushPending() {
        for (m in db.messages().pending()) {
            if (!reachable(m.peerId)) continue
            val env = try { Envelope.decode(m.pendingEnvelope!!) } catch (_: Exception) { continue }
            if (route(env)) db.messages().setStatus(m.msgId, Status.SENT)
        }
    }

    // ------------------------------------------------------------------ public API (UI)
    fun sendText(peerHex: String, text: String, mode: Int, secs: Int) {
        if (text.isBlank()) return
        scope.launch {
            val peer = db.peers().get(peerHex)
            if (peer == null || peer.kemPub.isEmpty()) { _events.tryEmit(UiEvent.NO_KEY); return@launch }
            val now = System.currentTimeMillis()
            val env = Envelope.seal(crypto, me, Envelope.KIND_MSG, peerHex.hexToBytes(), peer.kemPub,
                MsgPayload(now, mode, secs, text.trim()).encode(), now)
            val expire = if (mode == Ephemeral.AFTER_SEND) now + secs * 1000L else null
            db.messages().insert(MessageEntity(
                env.msgIdHex, peerHex, true, Kind.TEXT, vault.encryptText(text.trim(), env.msgIdHex),
                null, 0, null, now, Status.PENDING, mode, secs, expire, null, env.encode()))
            if (reachable(peerHex) && route(env)) db.messages().setStatus(env.msgIdHex, Status.SENT)
        }
    }

    fun sendFile(peerHex: String, uri: Uri, mode: Int, secs: Int) {
        scope.launch {
            val s = sessions[peerHex]?.takeIf { it.isOpen }
            if (s == null) { _events.tryEmit(UiEvent.NEED_DIRECT); return@launch }
            if (s.link.kind == LinkKind.BLE) { _events.tryEmit(UiEvent.BLE_NO_FILES); return@launch }
            val imp = try { store.importUri(ctx.contentResolver, uri) }
            catch (e: FileTooLargeException) { _events.tryEmit(UiEvent.FILE_TOO_BIG); return@launch }
            catch (e: Exception) { return@launch }

            val now = System.currentTimeMillis()
            val msgId = crypto.random(16)
            val offer = FileOffer(imp.fileId, msgId, imp.name, imp.mime, imp.size, imp.sha256, mode, secs, now)
            val expire = if (mode == Ephemeral.AFTER_SEND) now + secs * 1000L else null
            db.messages().insert(MessageEntity(
                msgId.toHex(), peerHex, true, Kind.FILE, vault.encryptText(imp.name, msgId.toHex()),
                imp.fileId.toHex(), imp.size, imp.mime, now, Status.PENDING, mode, secs, expire, null, null))
            files.sendFile(s, offer)
        }
    }

    /** عند فتح المحادثة: الرسائل "بعد القراءة" يبدأ مؤقتها ويُبلَّغ المرسل. */
    fun markRead(peerHex: String) {
        scope.launch {
            val now = System.currentTimeMillis()
            val peer = db.peers().get(peerHex)
            for (m in db.messages().unread(peerHex)) {
                val expire = if (m.ephMode == Ephemeral.AFTER_READ) now + m.ephSecs * 1000L else m.expireAt
                db.messages().markRead(m.msgId, now, expire)
                if (m.ephMode == Ephemeral.AFTER_READ && peer != null && peer.kemPub.isNotEmpty()) {
                    val ack = Envelope.seal(crypto, me, Envelope.KIND_READ_ACK, peerHex.hexToBytes(), peer.kemPub,
                        WireWriter().raw(m.msgId.hexToBytes()).i64(now).toByteArray(), now)
                    if (reachable(peerHex)) route(ack)
                }
            }
        }
    }

    fun deletePeer(peerHex: String) {
        scope.launch {
            db.messages().fileIds(peerHex).forEach { store.delete(it) }
            db.messages().deleteForPeer(peerHex)
            db.peers().delete(peerHex)
            sessions.remove(peerHex)?.close()
            refreshLive()
        }
    }

    fun decryptText(m: MessageEntity): String = try { vault.decryptText(m.body, m.msgId) } catch (_: Exception) { "⚠" }
    val cryptoId: String get() = crypto.id
    val qrPayload: String get() = DeviceIdentityManager.qrPayload(crypto, me)
    val fingerprint: String get() = DeviceIdentityManager.fingerprint(crypto, me.dsaPub)

    // ------------------------------------------------------------------ FileCallbacks
    override fun onProgress(fileIdHex: String, p: Progress?) {
        _transfers.value = if (p == null) _transfers.value - fileIdHex else _transfers.value + (fileIdHex to p)
    }

    override fun onIncoming(peerIdHex: String, offer: FileOffer, ok: Boolean) {
        if (!ok) return
        scope.launch {
            val now = System.currentTimeMillis()
            val expire = if (offer.ephMode == Ephemeral.AFTER_SEND) now + offer.ephSecs * 1000L else null
            val id = offer.msgId.toHex()
            db.messages().insert(MessageEntity(
                id, peerIdHex, false, Kind.FILE, vault.encryptText(offer.name, id),
                offer.fileId.toHex(), offer.size, offer.mime, now, Status.RECEIVED,
                offer.ephMode, offer.ephSecs, expire, null, null))
        }
    }

    override fun onOutgoingResult(msgIdHex: String, ok: Boolean) {
        scope.launch { db.messages().setStatus(msgIdHex, if (ok) Status.SENT else Status.FAILED) }
    }

    companion object { private const val ANNOUNCE_TTL = 5 * 60_000L }
}
