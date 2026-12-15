package com.keonhanh.app.data.remote

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

/**
 * BUG-11: listener bị từ chối quyền lúc mới mở thì phải nghe lại, không dừng hẳn.
 * Lỗi của Firestore không tạo được khi chạy test trên máy tính, nên dùng lỗi giả [Denied] và truyền điều kiện vào.
 */
class RetryOnPermissionDeniedTest {

    private class Denied : Exception("PERMISSION_DENIED")
    private class Offline : Exception("UNAVAILABLE")

    private val isDenied: (Throwable) -> Boolean = { it is Denied }

    @Test
    fun biTuChoiHaiLan_ngheLai_vanNhanDuocDuLieu() = runBlocking {
        var attempts = 0
        val source = flow {
            attempts++
            if (attempts <= 2) throw Denied()
            emit("tin nhắn")
        }
        assertEquals(listOf("tin nhắn"), source.retryOnPermissionDenied(baseDelayMs = 1, isDenied = isDenied).toList())
        assertEquals(3, attempts)
    }

    @Test
    fun loiKhac_khongThuLai() = runBlocking {
        var attempts = 0
        val source = flow<String> {
            attempts++
            throw Offline()
        }
        try {
            source.retryOnPermissionDenied(baseDelayMs = 1, isDenied = isDenied).toList()
            fail("Phải ném lỗi mất mạng ra ngoài")
        } catch (e: Offline) {
            // đúng: lỗi khác không được thử lại
        }
        assertEquals(1, attempts)
    }

    @Test
    fun biTuChoiMai_dungSauSoLanToiDa() = runBlocking {
        var attempts = 0
        val source = flow<String> {
            attempts++
            throw Denied()
        }
        try {
            source.retryOnPermissionDenied(maxRetries = 3, baseDelayMs = 1, isDenied = isDenied).toList()
            fail("Phải ném lỗi từ chối quyền sau khi hết lượt thử")
        } catch (e: Denied) {
            // đúng: hết lượt thì để lỗi đi tiếp
        }
        assertEquals("1 lần đầu + 3 lần thử lại", 4, attempts)
    }
}
