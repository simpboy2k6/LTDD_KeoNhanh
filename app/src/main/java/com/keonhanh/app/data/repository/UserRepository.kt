package com.keonhanh.app.data.repository

import com.google.firebase.firestore.FirebaseFirestore
import com.keonhanh.app.data.model.KeoStatus
import com.keonhanh.app.data.model.UserProfile
import com.keonhanh.app.data.remote.Attendance
import com.keonhanh.app.data.remote.MemberDoc
import com.keonhanh.app.data.remote.MemberState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await

interface UserRepository {
    suspend fun createUserProfile(userProfile: UserProfile): Result<Unit>
    suspend fun getUserProfile(uid: String): Result<UserProfile?>
    suspend fun ChangeUserName(name:String, uid: String): Result<Unit>
}

class FirestoreUserRepository(
    private val firestore: FirebaseFirestore
) : UserRepository {

    override suspend fun createUserProfile(userProfile: UserProfile): Result<Unit> {
        return try {
            // Tạo document trong collection "users" với ID chính là uid
            firestore.collection("users")
                .document(userProfile.uid)
                .set(userProfile)
                .await()
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun ChangeUserName(name: String, uid: String): Result<Unit> {
        return try{
            firestore.collection("users")
                .document(uid)
                .update("name",name).await()
            Result.success(Unit)
        }catch(e: Exception){
            Result.failure(e)
        }
    }
    override suspend fun getUserProfile(uid: String): Result<UserProfile?> {
        return try {
            val document = firestore.collection("users").document(uid).get().await()
            if (document.exists()) {
                val profile = document.toObject(UserProfile::class.java)
                Result.success(profile)
            } else {
                Result.success(null)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/** Tính điểm uy tín thật của một người dùng từ lịch sử các kèo đã kết thúc. */
suspend fun calculateUserTrust(
    uid: String,
    userRepository: UserRepository,
    memberRepository: MemberRepository,
    keoRepository: KeoRepository,
): Int? {
    val profile = userRepository.getUserProfile(uid).getOrNull()
    return try {
        // Đọc MỘT LẦN (có mạng thì lấy từ server). Trước đây lấy lần phát đầu của listener, có thể là dữ liệu
        // cũ trong bộ nhớ đệm của máy, nên cùng một người mà mỗi máy tính ra một điểm khác nhau (80% và 57%).
        val memberships = memberRepository.getMyMemberships(uid)
        val myMembersMap = HashMap<String, MemberDoc>()
        val joinedKeoIds = ArrayList<String>()

        for (membership in memberships) {
            if (membership.member.state == MemberState.JOINED) {
                myMembersMap[membership.keoId] = membership.member
                joinedKeoIds.add(membership.keoId)
            }
        }

        val keoDocs = keoRepository.getKeos(joinedKeoIds)
        val now = System.currentTimeMillis()
        var committedCount = 0
        var attendedCount = 0

        for (doc in keoDocs) {
            if (doc.effectiveStatus(now) == KeoStatus.ENDED) {
                committedCount++
                val myRow = myMembersMap[doc.id]
                val isCheckedIn = myRow != null &&
                    (myRow.checkInAt != null || myRow.attendance == Attendance.PRESENT)
                if (isCheckedIn) {
                    attendedCount++
                }
            }
        }

        UserProfile(
            attended = attendedCount,
            committed = committedCount,
            lateCancels = profile?.lateCancels ?: 0,
        ).trustPercent
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        profile?.trustPercent
    }
}

