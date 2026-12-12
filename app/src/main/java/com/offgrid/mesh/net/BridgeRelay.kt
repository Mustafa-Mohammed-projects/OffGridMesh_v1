package com.offgrid.mesh.net

import com.offgrid.mesh.crypto.Envelope

/**
 * منطق الجسر/الترحيل متعدد القفزات.
 *  - منع التكرار: ذاكرة LRU لمعرّفات الرسائل (Message UUID) التي رأيناها.
 *  - منع الحلقات: TTL يُنقَص في كل قفزة وتُسقَط الحزمة عند 1.
 *  - السلامة: لا تُمرَّر إلا الحزم ذات توقيع ML-DSA-87 صحيح (يتحقق منه المتحكّم قبل الاستدعاء).
 *  - الجسر لا يستطيع قراءة المحتوى (تشفير من الطرف للطرف).
 */
class BridgeRelay {
    private val seen = object : LinkedHashMap<String, Boolean>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 8192
    }

    /** true إذا كانت أول مرة نرى فيها هذا المعرّف. */
    @Synchronized fun firstSeen(msgIdHex: String): Boolean = seen.put(msgIdHex, true) == null

    /** يُرجع ترميز الحزمة بعد إنقاص TTL، أو null إن وجب إسقاطها. */
    fun prepareForward(env: Envelope): ByteArray? {
        if (env.ttl <= 1) return null
        env.ttl -= 1
        return env.encode()
    }
}
