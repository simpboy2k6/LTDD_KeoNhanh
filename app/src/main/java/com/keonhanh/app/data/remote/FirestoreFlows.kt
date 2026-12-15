package com.keonhanh.app.data.remote

import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.retryWhen

/*
 * Đổi listener realtime của Firestore thành Flow của Kotlin.
 * - Mỗi lần dữ liệu trên server đổi, Flow phát ra snapshot mới.
 * - Khi màn hình không còn collect (ViewModel bị hủy), awaitClose gỡ listener: không rò rỉ, không tốn lượt đọc.
 * - Lỗi (mất quyền, sai luật truy cập...) đi theo Flow; ViewModel bắt bằng .catch { }.
 */

/** Nghe một document. */
fun DocumentReference.snapshotFlow(): Flow<DocumentSnapshot> = callbackFlow {
    val registration = addSnapshotListener { snapshot, error ->
        if (error != null) {
            close(error)
        } else if (snapshot != null) {
            trySend(snapshot)
        }
    }
    awaitClose { registration.remove() }
}

/** Nghe kết quả một truy vấn (danh sách document). */
fun Query.snapshotFlow(): Flow<QuerySnapshot> = callbackFlow {
    val registration = addSnapshotListener { snapshot, error ->
        if (error != null) {
            close(error)
        } else if (snapshot != null) {
            trySend(snapshot)
        }
    }
    awaitClose { registration.remove() }
}

/** Lỗi Firestore từ chối quyền (luật truy cập không cho đọc hoặc ghi). */
fun Throwable.isPermissionDenied(): Boolean =
    this is FirebaseFirestoreException && code == FirebaseFirestoreException.Code.PERMISSION_DENIED

/**
 * Mở lại listener khi Firestore từ chối quyền (PERMISSION_DENIED), thay vì dừng hẳn.
 *
 * BUG-11: chủ kèo vừa tạo kèo thì app bắt đầu nghe chat ngay khi dòng members/{uid} mới nằm trong bộ nhớ máy,
 * lúc server chưa ghi xong. Luật "chỉ thành viên mới đọc tin nhắn" kiểm tra trên server nên từ chối,
 * và trước đây listener dừng luôn tới khi mở lại app. Chờ vài giây rồi nghe lại là server đã có dòng đó.
 *
 * Chỉ thử lại lỗi PERMISSION_DENIED, tối đa [maxRetries] lần, chờ lâu dần (2 s, 4 s, 6 s...).
 * Vẫn bị từ chối (ví dụ đã bị xóa khỏi kèo) thì để lỗi đi tiếp như cũ.
 */
fun <T> Flow<T>.retryOnPermissionDenied(
    maxRetries: Long = 5,
    baseDelayMs: Long = 2_000,
    // Tách riêng để unit test thay được: lớp lỗi của Firestore không tạo được khi chạy test trên máy tính
    isDenied: (Throwable) -> Boolean = { it.isPermissionDenied() },
): Flow<T> =
    retryWhen { cause, attempt ->
        if (isDenied(cause) && attempt < maxRetries) {
            delay(baseDelayMs * (attempt + 1))
            true
        } else {
            false
        }
    }
