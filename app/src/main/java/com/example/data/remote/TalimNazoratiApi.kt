package com.example.data.remote

import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Authenticated client for the Ta'lim Nazorati FastAPI backend.
 *
 * Supports Neon local-JWT authentication without requiring Firebase. Firebase ID-token
 * authentication remains an optional compatibility path for existing installations.
 */
class TalimNazoratiApi(
    private val auth: FirebaseAuth? = null,
    private val client: OkHttpClient = defaultClient,
    private val localAccessToken: (() -> String?)? = null
) {
    companion object {
        private const val BASE_URL = "https://talim-nazorati-api-sjj5.onrender.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Signs in with a local username/password account.
     * The returned access token is intentionally not persisted by this API class.
     * The caller must store it in Android Keystore-backed storage before using it.
     */
    suspend fun loginWithPassword(username: String, password: String): JSONObject {
        require(username.isNotBlank()) { "Loginni kiriting." }
        require(password.isNotBlank()) { "Parolni kiriting." }
        val payload = JSONObject()
            .put("username", username.trim())
            .put("password", password)
        return JSONObject(publicRequest("POST", "/v1/auth/login", payload))
    }

    private suspend fun publicRequest(
        method: String,
        path: String,
        payload: JSONObject? = null
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(BASE_URL + path)
            .header("Accept", "application/json")
        val request = when (method) {
            "POST" -> builder
                .post((payload ?: JSONObject()).toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            else -> throw IllegalArgumentException("Qo'llab-quvvatlanmaydigan HTTP usuli: $method")
        }
        client.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = try {
                    JSONObject(responseText).optString("detail", response.message)
                } catch (_: Exception) {
                    response.message
                }
                throw ApiException(response.code, detail.ifBlank { "Server xatosi" })
            }
            responseText
        }
    }

    suspend fun getMyProfile(): JSONObject =
        JSONObject(request("GET", "/v1/me"))

    suspend fun saveMyProfile(fullName: String, phone: String? = null): JSONObject {
        require(fullName.isNotBlank()) { "Ism-familiya kiritilishi kerak." }
        val payload = JSONObject().put("full_name", fullName.trim())
        if (!phone.isNullOrBlank()) payload.put("phone", phone.trim())
        return JSONObject(request("POST", "/v1/me", payload))
    }

    suspend fun listStudents(): JSONArray =
        JSONArray(request("GET", "/v1/students"))

    suspend fun listTeachers(): JSONArray =
        JSONArray(request("GET", "/v1/admin/teachers"))

    suspend fun listGroups(): JSONArray =
        JSONArray(request("GET", "/v1/groups"))

    suspend fun createTeacher(
        firebaseUid: String,
        fullName: String,
        phone: String? = null,
        email: String? = null,
        bio: String? = null
    ): JSONObject {
        require(firebaseUid.isNotBlank()) { "Ustoz identifikatori kiritilishi kerak." }
        require(fullName.isNotBlank()) { "Ustozning ism-familiyasi kiritilishi kerak." }
        val payload = JSONObject()
            .put("firebase_uid", firebaseUid.trim())
            .put("full_name", fullName.trim())
        if (!phone.isNullOrBlank()) payload.put("phone", phone.trim())
        if (!email.isNullOrBlank()) payload.put("email", email.trim())
        if (!bio.isNullOrBlank()) payload.put("bio", bio.trim())
        return JSONObject(request("POST", "/v1/admin/teachers", payload))
    }

    suspend fun createGroup(
        name: String,
        teacherId: String? = null,
        courseId: String? = null,
        scheduleText: String? = null
    ): JSONObject {
        require(name.isNotBlank()) { "Guruh nomini kiriting." }
        val payload = JSONObject().put("name", name.trim())
        if (!teacherId.isNullOrBlank()) payload.put("teacher_id", teacherId)
        if (!courseId.isNullOrBlank()) payload.put("course_id", courseId)
        if (!scheduleText.isNullOrBlank()) payload.put("schedule_text", scheduleText.trim())
        return JSONObject(request("POST", "/v1/admin/groups", payload))
    }

    suspend fun createStudent(
        firebaseUid: String,
        fullName: String,
        phone: String? = null,
        email: String? = null,
        studentCode: String? = null
    ): JSONObject {
        val payload = JSONObject()
            .put("firebase_uid", firebaseUid)
            .put("full_name", fullName.trim())
        if (!phone.isNullOrBlank()) payload.put("phone", phone.trim())
        if (!email.isNullOrBlank()) payload.put("email", email.trim())
        if (!studentCode.isNullOrBlank()) payload.put("student_code", studentCode.trim())
        return JSONObject(request("POST", "/v1/admin/students", payload))
    }

    suspend fun addScore(
        studentId: String,
        groupId: String,
        points: Double,
        reason: String? = null
    ): JSONObject {
        val payload = JSONObject()
            .put("student_id", studentId)
            .put("group_id", groupId)
            .put("points", points)
        if (!reason.isNullOrBlank()) payload.put("reason", reason.trim())
        return JSONObject(request("POST", "/v1/scores", payload))
    }

    suspend fun listScores(studentId: String? = null): JSONArray {
        val path = if (studentId.isNullOrBlank()) {
            "/v1/scores"
        } else {
            "/v1/scores?student_id=$studentId"
        }
        return JSONArray(request("GET", path))
    }

    suspend fun markAttendance(
        studentId: String,
        groupId: String,
        status: String,
        note: String? = null
    ): JSONObject {
        val payload = JSONObject()
            .put("student_id", studentId)
            .put("group_id", groupId)
            .put("status", status)
        if (!note.isNullOrBlank()) payload.put("note", note.trim())
        return JSONObject(request("POST", "/v1/attendance", payload))
    }

    suspend fun listAttendance(studentId: String? = null): JSONArray {
        val path = if (studentId.isNullOrBlank()) {
            "/v1/attendance"
        } else {
            "/v1/attendance?student_id=$studentId"
        }
        return JSONArray(request("GET", path))
    }

    suspend fun listHomework(studentId: String? = null): JSONArray {
        val path = if (studentId.isNullOrBlank()) "/v1/homework" else "/v1/homework?student_id=$studentId"
        return JSONArray(request("GET", path))
    }

    suspend fun saveHomework(
        studentId: String,
        groupId: String?,
        title: String,
        content: String = "",
        completionStatus: String = "BAJARILDI",
        readinessScore: Int = 100,
        teacherComment: String? = null,
        assignedDate: String? = null
    ): JSONObject {
        require(studentId.isNotBlank() && title.isNotBlank()) { "O'quvchi va vazifa nomini kiriting." }
        val payload = JSONObject()
            .put("student_id", studentId)
            .put("title", title.trim())
            .put("content", content)
            .put("completion_status", completionStatus)
            .put("readiness_score", readinessScore.coerceIn(0, 100))
        if (!groupId.isNullOrBlank()) payload.put("group_id", groupId)
        if (!teacherComment.isNullOrBlank()) payload.put("teacher_comment", teacherComment.trim())
        if (!assignedDate.isNullOrBlank()) payload.put("assigned_date", assignedDate)
        return JSONObject(request("POST", "/v1/homework", payload))
    }

    suspend fun listTests(groupId: String? = null): JSONArray {
        val path = if (groupId.isNullOrBlank()) "/v1/tests" else "/v1/tests?group_id=$groupId"
        return JSONArray(request("GET", path))
    }

    suspend fun createTest(
        title: String,
        subject: String = "",
        groupId: String? = null,
        durationMinutes: Int = 30,
        questions: JSONArray = JSONArray()
    ): JSONObject {
        require(title.isNotBlank()) { "Test nomini kiriting." }
        val payload = JSONObject()
            .put("title", title.trim())
            .put("subject", subject)
            .put("duration_minutes", durationMinutes.coerceIn(1, 600))
            .put("questions", questions)
        if (!groupId.isNullOrBlank()) payload.put("group_id", groupId)
        return JSONObject(request("POST", "/v1/tests", payload))
    }

    suspend fun submitTestAttempt(
        testId: String,
        studentId: String,
        groupId: String?,
        mode: String,
        answers: JSONArray,
        correctCount: Int,
        wrongCount: Int,
        percentage: Double,
        wrongQuestions: JSONArray = JSONArray(),
        uncertainQuestions: JSONArray = JSONArray(),
        raschTheta: Double = 0.0,
        raschSe: Double = 0.0,
        attemptKey: String? = null
    ): JSONObject {
        val payload = JSONObject()
            .put("test_id", testId)
            .put("student_id", studentId)
            .put("mode", mode)
            .put("answers", answers)
            .put("correct_count", correctCount.coerceAtLeast(0))
            .put("wrong_count", wrongCount.coerceAtLeast(0))
            .put("percentage", percentage.coerceIn(0.0, 100.0))
            .put("wrong_questions", wrongQuestions)
            .put("uncertain_questions", uncertainQuestions)
            .put("rasch_theta", raschTheta)
            .put("rasch_se", raschSe)
        if (!groupId.isNullOrBlank()) payload.put("group_id", groupId)
        if (!attemptKey.isNullOrBlank()) payload.put("attempt_key", attemptKey)
        return JSONObject(request("POST", "/v1/test-attempts", payload))
    }

    suspend fun listTestAttempts(studentId: String? = null): JSONArray {
        val path = if (studentId.isNullOrBlank()) "/v1/test-attempts" else "/v1/test-attempts?student_id=$studentId"
        return JSONArray(request("GET", path))
    }

    suspend fun listPayments(studentId: String? = null): JSONArray {
        val path = if (studentId.isNullOrBlank()) "/v1/payments" else "/v1/payments?student_id=$studentId"
        return JSONArray(request("GET", path))
    }

    suspend fun addPayment(
        studentId: String,
        amount: Double,
        paymentDate: String? = null,
        periodMonth: String? = null,
        method: String? = null,
        status: String = "paid",
        note: String? = null
    ): JSONObject {
        require(studentId.isNotBlank() && amount > 0) { "O'quvchi va to'lov summasini tekshiring." }
        val payload = JSONObject()
            .put("student_id", studentId)
            .put("amount", amount)
            .put("status", status)
        if (!paymentDate.isNullOrBlank()) payload.put("payment_date", paymentDate)
        if (!periodMonth.isNullOrBlank()) payload.put("period_month", periodMonth)
        if (!method.isNullOrBlank()) payload.put("method", method)
        if (!note.isNullOrBlank()) payload.put("note", note)
        return JSONObject(request("POST", "/v1/admin/payments", payload))
    }

    suspend fun listNotifications(): JSONArray =
        JSONArray(request("GET", "/v1/notifications"))

    suspend fun createNotification(
        type: String,
        title: String,
        message: String,
        studentId: String? = null
    ): JSONObject {
        val payload = JSONObject()
            .put("type", type)
            .put("title", title.trim())
            .put("message", message.trim())
        if (!studentId.isNullOrBlank()) payload.put("student_id", studentId)
        return JSONObject(request("POST", "/v1/notifications", payload))
    }

    suspend fun markNotificationRead(notificationId: String): JSONObject =
        JSONObject(request("POST", "/v1/notifications/$notificationId/read", JSONObject()))

    private suspend fun request(
        method: String,
        path: String,
        payload: JSONObject? = null
    ): String = withContext(Dispatchers.IO) {
        // Prefer the Neon API's local JWT when a local username/password session is supplied.
        // Keep Firebase ID-token auth as a backward-compatible fallback for existing installs.
        val localToken = localAccessToken?.invoke()?.takeIf { it.isNotBlank() }
        val token = localToken ?: run {
            val firebaseUser = auth?.currentUser
                ?: throw IllegalStateException("Neon tokeni topilmadi. Qayta tizimga kiring.")
            firebaseUser.getIdToken(false).await().token
                ?: throw IllegalStateException("Kirish tokenini olish imkoni bo'lmadi.")
        }

        val builder = Request.Builder()
            .url(BASE_URL + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")

        val request = when (method) {
            "GET" -> builder.get().build()
            "POST" -> builder
                .post((payload ?: JSONObject()).toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()
            else -> throw IllegalArgumentException("Qo'llab-quvvatlanmaydigan HTTP usuli: $method")
        }

        client.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = try {
                    JSONObject(responseText).optString("detail", response.message)
                } catch (_: Exception) {
                    response.message
                }
                throw ApiException(response.code, detail.ifBlank { "Server xatosi" })
            }
            responseText
        }
    }
}

class ApiException(
    val statusCode: Int,
    override val message: String
) : IOException(message)
