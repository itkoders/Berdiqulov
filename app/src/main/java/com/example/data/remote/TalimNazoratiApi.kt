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

    suspend fun createOrJoinAdminCenter(
        centerName: String?,
        adminCode: String,
        fullName: String
    ): JSONObject {
        require(adminCode.trim().length >= 4) { "Admin kodi kamida 4 ta belgidan iborat bo'lishi kerak." }
        val payload = JSONObject()
            .put("admin_code", adminCode.trim())
            .put("full_name", fullName.trim().ifBlank { "Administrator" })
        if (!centerName.isNullOrBlank()) payload.put("center_name", centerName.trim())
        return JSONObject(request("POST", "/v1/admin/center-access", payload))
    }

    suspend fun getMyCenter(): JSONObject =
        JSONObject(request("GET", "/v1/me/center"))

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


    suspend fun listHomework(studentId: String? = null): JSONArray =
        JSONArray(request("GET", "/v1/homework" + (studentId?.takeIf { it.isNotBlank() }?.let { "?student_id=$it" } ?: "")))

    suspend fun createHomework(studentId: String, groupId: String, title: String, content: String, assignedDate: String, status: String, readiness: Int, comment: String): JSONObject {
        val body = JSONObject().put("student_id",studentId).put("group_id",groupId).put("title",title)
            .put("content",content).put("assigned_date",assignedDate).put("completion_status",status)
            .put("readiness_score",readiness).put("teacher_comment",comment)
        return JSONObject(request("POST","/v1/homework",body))
    }

    suspend fun listTests(): JSONArray = JSONArray(request("GET","/v1/tests"))

    suspend fun createTest(title: String, subject: String, groupId: String, duration: Int, questions: JSONArray): JSONObject {
        val body=JSONObject().put("title",title).put("subject",subject).put("group_id",groupId)
            .put("duration_minutes",duration).put("questions",questions)
        return JSONObject(request("POST","/v1/tests",body))
    }

    suspend fun listTestAttempts(studentId: String? = null): JSONArray =
        JSONArray(request("GET","/v1/test-attempts" + (studentId?.takeIf { it.isNotBlank() }?.let { "?student_id=$it" } ?: "")))

    suspend fun createTestAttempt(attemptKey: String, testId: String, studentId: String, groupId: String, mode: String,
        answers: JSONArray, correct: Int, wrong: Int, percentage: Double, wrongQuestions: JSONArray,
        uncertain: JSONArray, theta: Double, se: Double): JSONObject {
        val body=JSONObject().put("attempt_key",attemptKey).put("test_id",testId).put("student_id",studentId)
            .put("group_id",groupId).put("mode",mode).put("answers",answers).put("correct_count",correct)
            .put("wrong_count",wrong).put("percentage",percentage).put("wrong_questions",wrongQuestions)
            .put("uncertain_questions",uncertain).put("rasch_theta",theta).put("rasch_se",se)
        return JSONObject(request("POST","/v1/test-attempts",body))
    }


    suspend fun createPayment(studentId: String, amount: Double, paymentDate: String, periodMonth: String,
        method: String, status: String, note: String): JSONObject {
        val body=JSONObject().put("student_id",studentId).put("amount",amount)
            .put("payment_date",paymentDate).put("period_month",periodMonth)
            .put("method",method).put("status",status).put("note",note)
        return JSONObject(request("POST","/v1/admin/payments",body))
    }

    suspend fun listNotifications(): JSONArray = JSONArray(request("GET","/v1/notifications"))

    suspend fun createNotification(studentId: String, type: String, title: String, message: String, sentTelegram: Boolean): JSONObject {
        val body=JSONObject().put("student_id",studentId).put("type",type).put("title",title)
            .put("message",message).put("sent_telegram",sentTelegram)
        return JSONObject(request("POST","/v1/notifications",body))
    }

    suspend fun createHomework(studentId:String,groupId:String,title:String,content:String,assignedDate:String,status:String,readinessScore:Int,comment:String):JSONObject {
        val p=JSONObject().put("student_id",studentId).put("group_id",groupId).put("title",title).put("content",content)
            .put("assigned_date",assignedDate).put("completion_status",status).put("readiness_score",readinessScore).put("teacher_comment",comment)
        return JSONObject(request("POST","/v1/homework",p))
    }
    suspend fun listHomework(studentId:String?=null):JSONArray =
        JSONArray(request("GET","/v1/homework"+(studentId?.let{"?student_id=$it"}?: "")))

    suspend fun createTest(title:String,subject:String,groupId:String,durationMinutes:Int,questions:JSONArray):JSONObject {
        val p=JSONObject().put("title",title).put("subject",subject).put("group_id",groupId)
            .put("duration_minutes",durationMinutes).put("questions",questions)
        return JSONObject(request("POST","/v1/tests",p))
    }
    suspend fun listTests():JSONArray = JSONArray(request("GET","/v1/tests"))

    suspend fun createTestAttempt(key:String,testId:String,studentId:String,groupId:String,mode:String,answers:JSONArray,
        correct:Int,wrongCount:Int,percentage:Double,wrongQuestions:JSONArray,uncertain:JSONArray,theta:Double,se:Double):JSONObject {
        val p=JSONObject().put("attempt_key",key).put("test_id",testId).put("student_id",studentId).put("group_id",groupId)
            .put("mode",mode).put("answers",answers).put("correct_count",correct).put("wrong_count",wrongCount)
            .put("percentage",percentage).put("wrong_questions",wrongQuestions).put("uncertain_questions",uncertain)
            .put("rasch_theta",theta).put("rasch_se",se)
        return JSONObject(request("POST","/v1/test-attempts",p))
    }
    suspend fun listTestAttempts(studentId:String?=null):JSONArray =
        JSONArray(request("GET","/v1/test-attempts"+(studentId?.let{"?student_id=$it"}?: "")))

    suspend fun createPayment(studentId:String,amount:Double,paymentDate:String,periodMonth:String,method:String,status:String,note:String):JSONObject {
        val p=JSONObject().put("student_id",studentId).put("amount",amount).put("payment_date",paymentDate)
            .put("period_month",periodMonth).put("method",method).put("status",status).put("note",note)
        return JSONObject(request("POST","/v1/admin/payments",p))
    }
    suspend fun listPayments(studentId:String?=null):JSONArray =
        JSONArray(request("GET","/v1/payments"+(studentId?.let{"?student_id=$it"}?: "")))

    suspend fun createNotification(studentId:String,type:String,title:String,message:String,sentTelegram:Boolean):JSONObject {
        val p=JSONObject().put("student_id",studentId).put("type",type).put("title",title).put("message",message).put("sent_telegram",sentTelegram)
        return JSONObject(request("POST","/v1/notifications",p))
    }
    suspend fun listNotifications():JSONArray = JSONArray(request("GET","/v1/notifications"))
    suspend fun markNotificationRead(id:String):JSONObject =
        JSONObject(request("POST","/v1/notifications/$id/read",JSONObject()))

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
