package com.offgrid.mesh.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * مجدول الحذف التلقائي: يحذف نهائياً الرسائل المؤقتة المنتهية ومرفقاتها المشفّرة والنسخ المؤقتة المفكوكة.
 * يعمل كل ثانية داخل الخدمة الأمامية، ويُنفَّذ فوراً عند فتح التطبيق لتنظيف ما انتهى أثناء التوقف.
 */
class EphemeralCleaner(
    private val db: MeshDatabase,
    private val store: AttachmentStore,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        store.clearCache()
        job = scope.launch {
            while (isActive) {
                runOnce()
                delay(1_000)
            }
        }
    }

    fun stop() { job?.cancel(); job = null }

    suspend fun runOnce() {
        val dao = db.messages()
        for (m in dao.expired(System.currentTimeMillis())) {
            m.fileId?.let { store.delete(it) }
            dao.delete(m.msgId)
        }
    }
}
