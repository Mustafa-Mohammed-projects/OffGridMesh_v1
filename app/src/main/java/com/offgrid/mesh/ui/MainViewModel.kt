package com.offgrid.mesh.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import com.offgrid.mesh.MeshApp
import com.offgrid.mesh.data.Kind
import com.offgrid.mesh.data.PeerEntity
import com.offgrid.mesh.net.Discovered
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

class UiMsg(
    val id: String, val outgoing: Boolean, val kind: Int, val text: String, val status: Int,
    val ephMode: Int, val ephSecs: Int, val expireAt: Long?, val fileId: String?, val size: Long, val mime: String?,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val c = (app as MeshApp).controller

    val live = c.live
    val discovered = c.discovered
    val bridge = c.bridgeEnabled
    val transfers = c.transfers
    val peers: Flow<List<PeerEntity>> = c.db.peers().all()

    fun messages(peer: String): Flow<List<UiMsg>> = c.db.messages().conversation(peer).map { list ->
        list.map {
            UiMsg(it.msgId, it.outgoing, it.kind, c.decryptText(it), it.status, it.ephMode, it.ephSecs,
                it.expireAt, it.fileId, it.fileSize, it.fileMime)
        }
    }.flowOn(Dispatchers.Default)

    fun send(peer: String, text: String, mode: Int, secs: Int) = c.sendText(peer, text, mode, secs)
    fun sendFile(peer: String, uri: Uri, mode: Int, secs: Int) = c.sendFile(peer, uri, mode, secs)
    fun markRead(peer: String) = c.markRead(peer)
    fun connect(d: Discovered) = c.connect(d)
    fun setBridge(on: Boolean) = c.setBridge(on)
    fun rescan() = c.rescan()
    fun forget(peer: String) = c.deletePeer(peer)
    fun rename(n: String) = c.rename(n)
    @Suppress("unused") val fileKind = Kind.FILE
}
