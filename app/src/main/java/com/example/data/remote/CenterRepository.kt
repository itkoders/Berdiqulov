package com.example.data.remote

import android.content.Context
import com.example.R
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBackupEntity
import com.example.data.local.SyncConflictEntity
import com.example.domain.model.AdminPortal
import com.example.domain.model.AssessmentTest
import com.example.domain.model.AttendanceRecord
import com.example.domain.model.AttendanceStatus
import com.example.domain.model.HomeworkRecord
import com.example.domain.model.HomeworkStatus
import com.example.domain.model.NotificationRecord
import com.example.domain.model.NotificationType
import com.example.domain.model.ParentPortalSnapshot
import com.example.domain.model.PaymentRecord
import com.example.domain.model.PaymentType
import com.example.domain.model.StudentAnalytics
import com.example.domain.model.StudentRecord
import com.example.domain.model.StudyGroup
import com.example.domain.model.TeacherInvite
import com.example.domain.model.TeacherRecord
import com.example.domain.model.TestAttempt
import com.example.domain.model.TestMode
import com.example.domain.model.TestQuestion
import com.example.domain.model.TutoringCenter
import com.example.domain.model.UserProfile
import com.example.domain.model.UserRole
import com.example.domain.portal.PortalCredentialsGenerator
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.PersistentCacheSettings
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class CenterRepository(
    dbProvider: () -> FirebaseFirestore,
    localDbProvider: () -> AppDatabase,
    private val auth: FirebaseAuth = Firebase.auth,
    private val api: TalimNazoratiApi = TalimNazoratiApi(auth)
) {
    private val db: FirebaseFirestore by lazy(dbProvider)
    private val localDb: AppDatabase by lazy(localDbProvider)

    constructor(
        db: FirebaseFirestore,
        localDb: AppDatabase,
        auth: FirebaseAuth = Firebase.auth
    ) : this(
        dbProvider = { db },
        localDbProvider = { localDb },
        auth = auth,
        api = TalimNazoratiApi(auth)
    )

    constructor(context: Context) : this(
        dbProvider = {
            FirebaseFirestore.getInstance(
                context.applicationContext.getString(R.string.firestore_database_id)
            ).apply {
                try {
                    firestoreSettings = FirebaseFirestoreSettings.Builder()
                        .setLocalCacheSettings(
                            PersistentCacheSettings.newBuilder()
                                .setSizeBytes(100L * 1024L * 1024L)
                                .build()
                        )
                        .build()
                } catch (_: IllegalStateException) {
                    // Settings already configured on this instance
                }
            }
        },
        localDbProvider = { AppDatabase.getInstance(context.applicationContext) }
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Amalni bajarish uchun Google orqali tizimga kiring.")
    }

    /**
     * Portal credentials are verified against the live Firestore document.
     * Reconnect and retry transient UNAVAILABLE/client-offline failures instead
     * of immediately showing the raw SDK error to the user.
     */
    private suspend fun getOnlineDocument(path: String): DocumentSnapshot {
        var lastError: Exception? = null
        // Wait for Firestore's transport to reconnect; a successful enableNetwork()
        // only switches the SDK online flag and does not mean the socket is ready.
        repeat(4) { attempt ->
            try {
                db.enableNetwork().await()
                delay(1_200L + (attempt * 1_500L))
                return db.document(path).get(Source.SERVER).await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val causes = generateSequence<Throwable>(e) { it.cause }.toList()
                val firestoreError = causes.filterIsInstance<FirebaseFirestoreException>().firstOrNull()
                val offlineMessage = causes.any {
                    it.message.orEmpty().contains("client is offline", ignoreCase = true) ||
                        it.message.orEmpty().contains("unable to resolve host", ignoreCase = true) ||
                        it.message.orEmpty().contains("network is unreachable", ignoreCase = true)
                }
                val isTransient = firestoreError?.code == FirebaseFirestoreException.Code.UNAVAILABLE ||
                    firestoreError?.code == FirebaseFirestoreException.Code.DEADLINE_EXCEEDED ||
                    offlineMessage
                if (!isTransient || attempt == 3) throw e
                // Retry after the SDK has had time to re-establish its network transport.
            }
        }
        throw lastError ?: IllegalStateException("Firestore serveriga ulanib bo'lmadi.")
    }

    private fun centerDoc(centerId: String) = db.collection("centers").document(centerId)

    private inline fun <reified T> observeSubcollection(
        centerId: String,
        subcollection: String,
        viewerUid: String
    ): Flow<List<T>> = flow {
        val uid = auth.currentUser?.uid
        if (uid.isNullOrBlank() || uid != viewerUid || centerId.isBlank()) {
            emit(emptyList())
            return@flow
        }
        val path = "centers/$centerId/$subcollection"
        emitAll(
            centerDoc(centerId)
                .collection(subcollection)
                .whereArrayContains("memberUids", uid)
                .snapshots()
                .map { snap ->
                    snap.toObjects(T::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsError == null && error is CancellationException) throw error
                    val toLog = fsError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.LIST, path)
                    }
                    // Keep the initial dashboard usable while this collection is migrated to Neon.
                    emit(emptyList())
                }
        )
    }

    /**
     * Ensures user profile and default TutoringCenter exist on first sign-in.
     * Returns the resolved centerId.
     */
    suspend fun ensureSessionInitialized(preferredCenterId: String?): Result<Pair<UserProfile, TutoringCenter>> {
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Tizimga kirilmagan"))
        val email = auth.currentUser?.email.orEmpty()
        val displayName = auth.currentUser?.displayName?.takeIf { it.isNotBlank() } ?: "O'qituvchi"
        val isAdminEmail = auth.currentUser?.isEmailVerified == true && email.equals("itkoders@gmail.com", ignoreCase = true)

        return try {
            // Prefer the Neon-backed profile and center for accounts created through the new Admin flow.
            // Existing teacher/parent sessions can still use the legacy Firestore path until migrated.
            val neonCenter = try { api.getMyCenter() } catch (_: Exception) { null }
            if (neonCenter != null && neonCenter.optString("id").isNotBlank()) {
                val adminUids = neonCenter.optJSONArray("admin_uids")?.let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        array.optString(index).takeIf { it.isNotBlank() && it != "null" }
                    }
                }.orEmpty()
                val centerId = neonCenter.optString("id")
                val centerOwnerUid = neonCenter.optString("owner_uid", uid).ifBlank { uid }
                val neonRole = neonCenter.optString("role", "admin").uppercase()
                val authorizedAdminUids = (adminUids + if (neonRole == "ADMIN") listOf(uid) else emptyList())
                    .filter { it.isNotBlank() && !it.startsWith("pending_") && !it.startsWith("teacher_") }
                    .distinct()
                    .take(20)
                val centerMembers = (authorizedAdminUids + centerOwnerUid)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(50)
                // The Admin center is created in Neon. Mirror its authorization metadata
                // into Firestore so legacy subcollection writes can be authorized safely.
                // Do not overwrite an existing center document or its data.
                val mirrorRef = centerDoc(centerId)
                val testWeight = neonCenter.optInt("test_weight", 50).coerceIn(0, 100)
                val attendanceWeight = neonCenter.optInt("attendance_weight", 25).coerceIn(0, 100)
                val homeworkWeight = (100 - testWeight - attendanceWeight).coerceIn(0, 100)
                val mirrorPayload = mapOf(
                    "ownerUid" to centerOwnerUid,
                    "name" to neonCenter.optString("name", "Ta'lim Nazorati Markazi").ifBlank { "Ta'lim Nazorati Markazi" },
                    "memberUids" to centerMembers,
                    "adminUids" to authorizedAdminUids,
                    "testWeight" to testWeight.toLong(),
                    "attendanceWeight" to attendanceWeight.toLong(),
                    "homeworkWeight" to homeworkWeight.toLong(),
                    "parentPortalEnabled" to neonCenter.optBoolean("parent_portal_enabled", true),
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                // A read of a missing center is denied by current Firestore rules.
                // Try the authorized owner write first; if it already exists, verify access by reading it.
                try {
                    mirrorRef.set(mirrorPayload).await()
                } catch (writeError: Exception) {
                    val existingMirror = try {
                        mirrorRef.get().await()
                    } catch (_: Exception) {
                        throw writeError
                    }
                    if (!existingMirror.exists()) throw writeError
                }
                val neonProfile = UserProfile(
                    id = neonCenter.optString("user_id"),
                    userId = neonCenter.optString("firebase_uid", uid),
                    email = neonCenter.optString("email", email),
                    displayName = neonCenter.optString("full_name", displayName),
                    role = neonRole,
                    centerId = centerId,
                    subject = "Umumiy",
                    active = neonCenter.optBoolean("is_active", true)
                )
                val neonTutoringCenter = TutoringCenter(
                    id = centerId,
                    ownerUid = centerOwnerUid,
                    name = neonCenter.optString("name", "Ta'lim Nazorati Markazi"),
                    memberUids = centerMembers,
                    adminUids = authorizedAdminUids,
                    adminCodeHash = neonCenter.optString("admin_code_hash"),
                    lastAdminKey = neonCenter.optString("admin_code_hash"),
                    testWeight = neonCenter.optLong("test_weight", 50L),
                    attendanceWeight = neonCenter.optLong("attendance_weight", 25L),
                    homeworkWeight = neonCenter.optLong("homework_weight", 25L),
                    parentPortalEnabled = neonCenter.optBoolean("parent_portal_enabled", true)
                )
                return Result.success(neonProfile to neonTutoringCenter)
            }

            val userRef = db.collection("users").document(uid)
            val userSnap = userRef.get().await()
            var profile = userSnap.toObject(UserProfile::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)

            val resolvedCenterId = preferredCenterId?.takeIf { it.isNotBlank() }
                ?: profile?.centerId?.takeIf { it.isNotBlank() }
                ?: uid

            if (profile == null) {
                val role = if (isAdminEmail) UserRole.ADMIN.name else UserRole.TEACHER.name
                val payload = mapOf(
                    "userId" to uid,
                    "email" to email,
                    "displayName" to displayName,
                    "role" to role,
                    "centerId" to resolvedCenterId,
                    "subject" to "Umumiy",
                    "active" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                userRef.set(payload).await()
                profile = UserProfile(
                    id = uid,
                    userId = uid,
                    email = email,
                    displayName = displayName,
                    role = role,
                    centerId = resolvedCenterId,
                    subject = "Umumiy",
                    active = true
                )
            }

            val cRef = centerDoc(resolvedCenterId)
            var centerError: FirebaseFirestoreException? = null
            val cSnap = try {
                cRef.get().await()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                centerError = generateSequence<Throwable>(e) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                null
            }
            var center = cSnap?.toObject(TutoringCenter::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)

            if (center == null && resolvedCenterId != uid && profile.role == UserRole.TEACHER.name &&
                centerError?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
            ) {
                return Result.failure(
                    IllegalStateException("Sizning markazga kirishingiz administrator tomonidan to'xtatilgan. Yangi kod olish uchun administratorga murojaat qiling.")
                )
            }

            if (center == null && resolvedCenterId == uid) {
                val centerPayload = mapOf(
                    "ownerUid" to uid,
                    "name" to "Ta'lim Nazorati Markazi",
                    "memberUids" to listOf(uid),
                    "adminUids" to listOf(uid),
                    "testWeight" to 50L,
                    "attendanceWeight" to 25L,
                    "homeworkWeight" to 25L,
                    "parentPortalEnabled" to true,
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                cRef.set(centerPayload).await()
                center = TutoringCenter(
                    id = uid,
                    ownerUid = uid,
                    name = "Ta'lim Nazorati Markazi",
                    memberUids = listOf(uid),
                    testWeight = 50L,
                    attendanceWeight = 25L,
                    homeworkWeight = 25L,
                    parentPortalEnabled = true,
                    version = 1L
                )
            } else if (center == null) {
                // Fallback to personal center if invited center does not exist
                val ownRef = centerDoc(uid)
                val ownSnap = ownRef.get().await()
                center = ownSnap.toObject(TutoringCenter::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                    ?: run {
                        val centerPayload = mapOf(
                            "ownerUid" to uid,
                            "name" to "Ta'lim Nazorati Markazi",
                            "memberUids" to listOf(uid),
                            "adminUids" to listOf(uid),
                            "testWeight" to 50L,
                            "attendanceWeight" to 25L,
                            "homeworkWeight" to 25L,
                            "parentPortalEnabled" to true,
                            "version" to 1L,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                        ownRef.set(centerPayload).await()
                        TutoringCenter(id = uid, ownerUid = uid, memberUids = listOf(uid))
                    }
            } else if (center.ownerUid != uid && !center.adminUids.contains(uid) && profile.role == UserRole.TEACHER.name) {
                val myTeacher = try {
                    centerDoc(center.id).collection("teachers")
                        .whereArrayContains("memberUids", uid)
                        .get().await()
                        .toObjects(TeacherRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                        .firstOrNull { it.teacherUid == uid }
                } catch (_: Exception) {
                    null
                }
                if (myTeacher != null && !myTeacher.active) {
                    return Result.failure(
                        IllegalStateException("Sizning o'qituvchi hisobingiz administrator tomonidan vaqtincha bloklangan.")
                    )
                }
            }

            Result.success(profile to center)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, "users/$uid")
            Result.failure(e)
        }
    }

    fun observeCenter(centerId: String, viewerUid: String): Flow<TutoringCenter?> = flow {
        val uid = auth.currentUser?.uid
        if (uid.isNullOrBlank() || uid != viewerUid || centerId.isBlank()) {
            emit(null)
            return@flow
        }
        // Center settings are read from Neon; no Firestore document is required for the Admin flow.
        try {
            val json = api.getMyCenter()
            if (json.optString("id") == centerId) {
                val adminUids = json.optJSONArray("admin_uids")?.let { array ->
                    (0 until array.length()).mapNotNull { index ->
                        array.optString(index).takeIf { it.isNotBlank() && it != "null" }
                    }
                }.orEmpty()
                emit(
                    TutoringCenter(
                        id = centerId,
                        ownerUid = json.optString("owner_uid", uid),
                        name = json.optString("name", "Ta'lim Nazorati Markazi"),
                        memberUids = adminUids,
                        adminUids = adminUids,
                        adminCodeHash = json.optString("admin_code_hash"),
                        lastAdminKey = json.optString("admin_code_hash"),
                        testWeight = json.optLong("test_weight", 50L),
                        attendanceWeight = json.optLong("attendance_weight", 25L),
                        homeworkWeight = json.optLong("homework_weight", 25L),
                        parentPortalEnabled = json.optBoolean("parent_portal_enabled", true)
                    )
                )
            } else {
                emit(null)
            }
        } catch (_: Exception) {
            emit(null)
        }
    }

    fun observeTeachers(centerId: String, uid: String): Flow<List<TeacherRecord>> =
        observeSubcollection(centerId, "teachers", uid)

    fun observeGroups(centerId: String, uid: String): Flow<List<StudyGroup>> =
        observeSubcollection(centerId, "groups", uid)

    fun observeStudents(centerId: String, uid: String): Flow<List<StudentRecord>> =
        observeSubcollection(centerId, "students", uid)

    fun observeAttendance(centerId: String, uid: String): Flow<List<AttendanceRecord>> =
        observeSubcollection(centerId, "attendance", uid)

    fun observeHomework(centerId: String, uid: String): Flow<List<HomeworkRecord>> =
        observeSubcollection(centerId, "homework", uid)

    fun observeTests(centerId: String, uid: String): Flow<List<AssessmentTest>> =
        observeSubcollection(centerId, "tests", uid)

    fun observeTestAttempts(centerId: String, uid: String): Flow<List<TestAttempt>> =
        observeSubcollection(centerId, "testAttempts", uid)

    fun observePayments(centerId: String, uid: String): Flow<List<PaymentRecord>> =
        observeSubcollection(centerId, "payments", uid)

    fun observeNotifications(centerId: String, uid: String): Flow<List<NotificationRecord>> =
        observeSubcollection(centerId, "notifications", uid)

    fun observeConflicts(): Flow<List<SyncConflictEntity>> = flow {
        emitAll(localDb.maintenanceDao().observeConflicts())
    }.flowOn(Dispatchers.IO)

    fun observeLatestBackup(): Flow<LocalBackupEntity?> = flow {
        emitAll(localDb.maintenanceDao().observeLatestBackup())
    }.flowOn(Dispatchers.IO)

    suspend fun resolveLocalConflict(id: Int, strategy: String) {
        localDb.maintenanceDao().markConflictResolved(id, strategy)
    }

    private suspend fun checkOptimisticVersion(
        collectionName: String,
        docId: String,
        expectedVersion: Long,
        localSummary: String
    ) {
        try {
            val snap = db.document(collectionName).get().await()
            val remoteVersion = snap.getLong("version") ?: expectedVersion
            if (remoteVersion > expectedVersion) {
                localDb.maintenanceDao().insertConflict(
                    SyncConflictEntity(
                        collectionName = collectionName.substringBeforeLast("/"),
                        documentId = docId,
                        localSummary = localSummary,
                        remoteSummary = "Bulut versiyasi: v$remoteVersion (lokal: v$expectedVersion)",
                        resolutionStrategy = "Oxirgi yangilanish saqlandi (LWW + v${remoteVersion + 1})"
                    )
                )
            }
        } catch (_: Exception) {
            // Offline: Firestore persistent cache queues write cleanly
        }
    }

    // --- MUTATIONS ---

    suspend fun updateCenterWeights(
        center: TutoringCenter,
        name: String,
        testWeight: Int,
        attendanceWeight: Int,
        homeworkWeight: Int,
        parentPortalEnabled: Boolean
    ): Result<Unit> {
        val path = "centers/${center.id}"
        return try {
            requireUserId()
            require(testWeight + attendanceWeight + homeworkWeight == 100) {
                "Baholash foizlari yig'indisi 100% bo'lishi shart."
            }
            centerDoc(center.id).update(
                mapOf(
                    "name" to name.trim().take(120),
                    "testWeight" to testWeight.toLong(),
                    "attendanceWeight" to attendanceWeight.toLong(),
                    "homeworkWeight" to homeworkWeight.toLong(),
                    "parentPortalEnabled" to parentPortalEnabled,
                    "version" to center.version + 1L,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private fun mergedMembers(center: TutoringCenter, extraUid: String? = null): List<String> =
        (center.memberUids + center.ownerUid + center.adminUids + listOfNotNull(extraUid))
            .filter { it.isNotBlank() && !it.startsWith("pending_") && !it.startsWith("teacher_") }
            .distinct()
            .take(50)

    suspend fun addTeacher(
        center: TutoringCenter,
        fullName: String,
        email: String,
        phone: String,
        subject: String,
        teacherUidInput: String
    ): Result<Unit> {
        return createOrUpdateTeacherWithCredentials(
            center = center,
            existingTeacher = null,
            fullName = fullName,
            phone = phone,
            subject = subject,
            salaryPercent = 40.0,
            canManageStudents = true,
            canManageTests = true,
            canManagePayments = false,
            assignedGroupIds = emptyList(),
            allGroups = emptyList(),
            allStudents = emptyList(),
            emailHint = email,
            explicitTeacherUid = teacherUidInput
        ).map { }
    }

    suspend fun createOrUpdateTeacherWithCredentials(
        center: TutoringCenter,
        existingTeacher: TeacherRecord?,
        fullName: String,
        phone: String,
        subject: String,
        salaryPercent: Double,
        canManageStudents: Boolean,
        canManageTests: Boolean,
        canManagePayments: Boolean,
        assignedGroupIds: List<String>,
        allGroups: List<StudyGroup>,
        allStudents: List<StudentRecord>,
        customLogin: String = "",
        customCode: String = "",
        regenerateCode: Boolean = false,
        emailHint: String = "",
        explicitTeacherUid: String = ""
    ): Result<TeacherRecord> {
        val cleanName = fullName.trim().take(120)
        val id = existingTeacher?.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/teachers/$id"
        return try {
            val uid = requireUserId()
            val cleanSubject = subject.trim().ifBlank { "Umumiy" }.take(100)
            val cleanPhone = phone.trim().take(40)
            val cleanSalary = salaryPercent.coerceIn(0.0, 100.0)
            val cleanGroupIds = assignedGroupIds.distinct().take(50)

            val generated = PortalCredentialsGenerator.generateForTeacher(cleanName)
            val finalLogin = PortalCredentialsGenerator.normalizeLogin(customLogin)
                .ifBlank { existingTeacher?.portalLogin?.takeIf { it.isNotBlank() } ?: generated.login }
                .take(64)
            val finalCode = if (regenerateCode) {
                generated.code
            } else {
                PortalCredentialsGenerator.normalizeCode(customCode)
                    .ifBlank { existingTeacher?.portalCode?.takeIf { it.isNotBlank() } ?: generated.code }
            }.take(32)
            val finalInviteKey = PortalCredentialsGenerator.computePortalKey(finalLogin, finalCode)

            val resolvedTeacherUid = existingTeacher?.teacherUid?.takeIf { it.isNotBlank() }
                ?: explicitTeacherUid.trim().takeIf { it.isNotBlank() }
                ?: "pending_$id"
            val isClaimed = !resolvedTeacherUid.startsWith("pending_") && !resolvedTeacherUid.startsWith("teacher_")
            val isActive = existingTeacher?.active ?: true
            val resolvedEmail = existingTeacher?.email?.ifBlank { emailHint.trim() } ?: emailHint.trim().take(200)
            val baseMembers = (center.memberUids + center.ownerUid + uid)
                .filter { it.isNotBlank() && !it.startsWith("pending_") && !it.startsWith("teacher_") }
            val resolvedMembers = if (isClaimed && isActive) {
                (baseMembers + resolvedTeacherUid).distinct().take(50)
            } else {
                baseMembers.distinct().take(50)
            }

            val teacherRef = centerDoc(center.id).collection("teachers").document(id)
            val nextVersion = if (existingTeacher == null) 1L else existingTeacher.version + 1L

            if (existingTeacher == null) {
                val payload = mapOf(
                    "ownerUid" to center.ownerUid,
                    "teacherUid" to resolvedTeacherUid,
                    "memberUids" to resolvedMembers,
                    "fullName" to cleanName,
                    "email" to resolvedEmail,
                    "phone" to cleanPhone,
                    "subject" to cleanSubject,
                    "active" to isActive,
                    "portalLogin" to finalLogin,
                    "portalCode" to finalCode,
                    "inviteKey" to finalInviteKey,
                    "lastInviteKey" to "",
                    "assignedGroupIds" to cleanGroupIds,
                    "canManageStudents" to canManageStudents,
                    "canManageTests" to canManageTests,
                    "canManagePayments" to canManagePayments,
                    "salaryPercent" to cleanSalary,
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                teacherRef.set(payload).await()
            } else {
                teacherRef.update(
                    mapOf(
                        "memberUids" to resolvedMembers,
                        "fullName" to cleanName,
                        "phone" to cleanPhone,
                        "subject" to cleanSubject,
                        "portalLogin" to finalLogin,
                        "portalCode" to finalCode,
                        "inviteKey" to finalInviteKey,
                        "assignedGroupIds" to cleanGroupIds,
                        "canManageStudents" to canManageStudents,
                        "canManageTests" to canManageTests,
                        "canManagePayments" to canManagePayments,
                        "salaryPercent" to cleanSalary,
                        "version" to nextVersion,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            // Write or update secret-keyed /teacherInvites/{inviteKey} (never stores raw portalCode!)
            val inviteRef = db.collection("teacherInvites").document(finalInviteKey)
            val existingInviteSnap = try { inviteRef.get().await() } catch (_: Exception) { null }
            val inviteCommon = mapOf(
                "teacherUid" to center.ownerUid,
                "memberUids" to resolvedMembers,
                "centerName" to center.name.trim().ifBlank { "Ta'lim Nazorati Markazi" }.take(120),
                "fullName" to cleanName,
                "phone" to cleanPhone,
                "subject" to cleanSubject,
                "portalLogin" to finalLogin,
                "active" to isActive,
                "claimedUid" to if (isClaimed) resolvedTeacherUid else "",
                "claimedEmail" to resolvedEmail,
                "canManageStudents" to canManageStudents,
                "canManageTests" to canManageTests,
                "canManagePayments" to canManagePayments,
                "salaryPercent" to cleanSalary,
                "updatedAt" to FieldValue.serverTimestamp()
            )
            if (existingInviteSnap != null && existingInviteSnap.exists()) {
                val invVersion = (existingInviteSnap.getLong("version") ?: 1L) + 1L
                inviteRef.update(inviteCommon + ("version" to invVersion)).await()
            } else {
                inviteRef.set(
                    inviteCommon + mapOf(
                        "ownerUid" to center.ownerUid,
                        "centerId" to center.id,
                        "teacherRecordId" to id,
                        "version" to 1L,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            val oldInviteKey = existingTeacher?.inviteKey.orEmpty()
            if (oldInviteKey.isNotBlank() && oldInviteKey != finalInviteKey && oldInviteKey.matches(Regex("^[a-f0-9]{64}$"))) {
                try {
                    db.collection("teacherInvites").document(oldInviteKey).delete().await()
                } catch (_: Exception) {
                    // Best-effort cleanup of rotated invite
                }
            }

            // Sync group assignments and student membership
            allGroups.forEach { grp ->
                val shouldBeAssigned = grp.id in cleanGroupIds
                if (shouldBeAssigned) {
                    val grpMembers = if (isClaimed && isActive) {
                        (grp.memberUids + center.ownerUid + resolvedTeacherUid).distinct().take(50)
                    } else {
                        (grp.memberUids + center.ownerUid).distinct().take(50)
                    }
                    val targetTeacherUid = if (isClaimed) resolvedTeacherUid else grp.teacherUid.ifBlank { center.ownerUid }
                    if (grp.assignedTeacherId != id || grp.teacherName != cleanName || grp.teacherUid != targetTeacherUid || grp.memberUids != grpMembers) {
                        try {
                            centerDoc(center.id).collection("groups").document(grp.id).update(
                                mapOf(
                                    "assignedTeacherId" to id,
                                    "teacherName" to cleanName,
                                    "teacherUid" to targetTeacherUid,
                                    "memberUids" to grpMembers,
                                    "version" to grp.version + 1L,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            ).await()
                        } catch (_: Exception) {}
                    }
                    if (isClaimed && isActive) {
                        allStudents.filter { it.groupId == grp.id }.forEach { st ->
                            val stMembers = (st.memberUids + center.ownerUid + resolvedTeacherUid).distinct().take(50)
                            if (st.teacherUid != resolvedTeacherUid || !st.memberUids.contains(resolvedTeacherUid)) {
                                try {
                                    centerDoc(center.id).collection("students").document(st.id).update(
                                        mapOf(
                                            "teacherUid" to resolvedTeacherUid,
                                            "memberUids" to stMembers,
                                            "version" to st.version + 1L,
                                            "updatedAt" to FieldValue.serverTimestamp()
                                        )
                                    ).await()
                                } catch (_: Exception) {}
                            }
                        }
                    }
                } else if (grp.assignedTeacherId == id) {
                    try {
                        centerDoc(center.id).collection("groups").document(grp.id).update(
                            mapOf(
                                "assignedTeacherId" to "",
                                "version" to grp.version + 1L,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    } catch (_: Exception) {}
                }
            }

            Result.success(
                TeacherRecord(
                    id = id,
                    ownerUid = center.ownerUid,
                    teacherUid = resolvedTeacherUid,
                    memberUids = resolvedMembers,
                    fullName = cleanName,
                    email = resolvedEmail,
                    phone = cleanPhone,
                    subject = cleanSubject,
                    active = isActive,
                    portalLogin = finalLogin,
                    portalCode = finalCode,
                    inviteKey = finalInviteKey,
                    assignedGroupIds = cleanGroupIds,
                    canManageStudents = canManageStudents,
                    canManageTests = canManageTests,
                    canManagePayments = canManagePayments,
                    salaryPercent = cleanSalary,
                    version = nextVersion
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun toggleTeacherActiveStatus(
        center: TutoringCenter,
        teacher: TeacherRecord,
        active: Boolean,
        allGroups: List<StudyGroup>,
        allStudents: List<StudentRecord>
    ): Result<Unit> {
        val path = "centers/${center.id}/teachers/${teacher.id}"
        return try {
            requireUserId()
            val claimedUid = teacher.teacherUid.takeIf { teacher.isClaimedByTeacher() }
            val nextTeacherMembers = if (claimedUid != null && active) {
                (teacher.memberUids + center.ownerUid + claimedUid).distinct().take(50)
            } else if (claimedUid != null) {
                (teacher.memberUids.filterNot { it == claimedUid } + center.ownerUid).distinct().take(50)
            } else {
                teacher.memberUids.ifEmpty { listOf(center.ownerUid) }
            }

            centerDoc(center.id).collection("teachers").document(teacher.id).update(
                mapOf(
                    "active" to active,
                    "memberUids" to nextTeacherMembers,
                    "version" to teacher.version + 1L,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            if (teacher.inviteKey.matches(Regex("^[a-f0-9]{64}$"))) {
                try {
                    db.collection("teacherInvites").document(teacher.inviteKey).update(
                        mapOf(
                            "active" to active,
                            "version" to FieldValue.increment(1L),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } catch (_: Exception) {}
            }

            if (claimedUid != null) {
                val updatedCenterMembers = if (active) {
                    (center.memberUids + center.ownerUid + claimedUid).distinct().take(50)
                } else {
                    (center.memberUids.filterNot { it == claimedUid } + center.ownerUid).distinct().take(50)
                }
                centerDoc(center.id).update(
                    mapOf(
                        "memberUids" to updatedCenterMembers,
                        "version" to center.version + 1L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()

                allGroups.filter { it.assignedTeacherId == teacher.id || it.teacherUid == claimedUid }.forEach { grp ->
                    val members = if (active) {
                        (grp.memberUids + center.ownerUid + claimedUid).distinct().take(50)
                    } else {
                        (grp.memberUids.filterNot { it == claimedUid } + center.ownerUid).distinct().take(50)
                    }
                    try {
                        centerDoc(center.id).collection("groups").document(grp.id).update(
                            mapOf(
                                "memberUids" to members,
                                "version" to grp.version + 1L,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    } catch (_: Exception) {}
                }
                allStudents.filter { it.teacherUid == claimedUid || it.memberUids.contains(claimedUid) }.forEach { st ->
                    val members = if (active) {
                        (st.memberUids + center.ownerUid + claimedUid).distinct().take(50)
                    } else {
                        (st.memberUids.filterNot { it == claimedUid } + center.ownerUid).distinct().take(50)
                    }
                    try {
                        centerDoc(center.id).collection("students").document(st.id).update(
                            mapOf(
                                "memberUids" to members,
                                "version" to st.version + 1L,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    } catch (_: Exception) {}
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteTeacherAndRevokeInvite(
        center: TutoringCenter,
        teacher: TeacherRecord
    ): Result<Unit> {
        val path = "centers/${center.id}/teachers/${teacher.id}"
        return try {
            requireUserId()
            centerDoc(center.id).collection("teachers").document(teacher.id).delete().await()
            if (teacher.inviteKey.matches(Regex("^[a-f0-9]{64}$"))) {
                try {
                    db.collection("teacherInvites").document(teacher.inviteKey).delete().await()
                } catch (_: Exception) {}
            }
            if (teacher.isClaimedByTeacher()) {
                val remainingMembers = (center.memberUids.filterNot { it == teacher.teacherUid } + center.ownerUid).distinct()
                centerDoc(center.id).update(
                    mapOf(
                        "memberUids" to remainingMembers,
                        "version" to center.version + 1L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun syncTeacherMembershipToAssignedDocs(
        center: TutoringCenter,
        teacher: TeacherRecord,
        groups: List<StudyGroup>,
        students: List<StudentRecord>
    ) {
        if (!teacher.isClaimedByTeacher() || !teacher.active) return
        val uid = teacher.teacherUid
        val assignedGroups = groups.filter {
            it.assignedTeacherId == teacher.id || it.id in teacher.assignedGroupIds
        }
        assignedGroups.forEach { grp ->
            if (!grp.memberUids.contains(uid) || grp.teacherUid != uid) {
                val nextMembers = (grp.memberUids + center.ownerUid + uid).distinct().take(50)
                try {
                    centerDoc(center.id).collection("groups").document(grp.id).update(
                        mapOf(
                            "teacherUid" to uid,
                            "memberUids" to nextMembers,
                            "version" to grp.version + 1L,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } catch (_: Exception) {}
            }
            students.filter { it.groupId == grp.id }.forEach { st ->
                if (!st.memberUids.contains(uid) || st.teacherUid != uid) {
                    val nextMembers = (st.memberUids + center.ownerUid + uid).distinct().take(50)
                    try {
                        centerDoc(center.id).collection("students").document(st.id).update(
                            mapOf(
                                "teacherUid" to uid,
                                "memberUids" to nextMembers,
                                "version" to st.version + 1L,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    } catch (_: Exception) {}
                }
            }
        }
    }

    suspend fun verifyAndClaimTeacherInvite(loginInput: String, codeInput: String): Result<TeacherInvite> {
        val cleanLogin = PortalCredentialsGenerator.normalizeLogin(loginInput)
        val cleanCode = PortalCredentialsGenerator.normalizeCode(codeInput)
        if (cleanLogin.isBlank() || cleanCode.isBlank()) {
            return Result.failure(IllegalArgumentException("Login va kirish kodini to'liq kiriting."))
        }
        val inviteKey = PortalCredentialsGenerator.computePortalKey(cleanLogin, cleanCode)
        val path = "teacherInvites/$inviteKey"
        return try {
            // The Firestore client can remain manually offline after lifecycle/network changes.
            // Explicitly request a network re-enable before the first server read/write.
            val uid = requireUserId()
            val email = auth.currentUser?.email.orEmpty().take(200)
            val inviteRef = db.collection("teacherInvites").document(inviteKey)
            val inviteSnap = getOnlineDocument(path)
            if (!inviteSnap.exists()) {
                return Result.failure(IllegalArgumentException("Login yoki kirish kodi noto'g'ri. Markaz administratoridan tekshiring."))
            }
            val invite = inviteSnap.toObject(TeacherInvite::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?: return Result.failure(IllegalStateException("O'qituvchi taklifi o'qilmadi."))
            if (!invite.active) {
                return Result.failure(IllegalStateException("Ushbu kirish kodi administrator tomonidan o'chirilgan."))
            }
            if (invite.claimedUid.isNotBlank() && invite.claimedUid != uid) {
                return Result.failure(IllegalStateException("Bu login va kod boshqa Google hisobiga biriktirilgan."))
            }

            if (invite.claimedUid != uid || !invite.memberUids.contains(uid)) {
                inviteRef.update(
                    mapOf(
                        "claimedUid" to uid,
                        "claimedEmail" to email,
                        "memberUids" to FieldValue.arrayUnion(uid),
                        "version" to invite.version + 1L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            // Atomically self-join center & teacher record without requiring pre-join read
            centerDoc(invite.centerId).update(
                mapOf(
                    "memberUids" to FieldValue.arrayUnion(uid),
                    "lastInviteKey" to inviteKey,
                    "version" to FieldValue.increment(1L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            val teacherRef = centerDoc(invite.centerId).collection("teachers").document(invite.teacherRecordId)
            teacherRef.update(
                mapOf(
                    "teacherUid" to uid,
                    "email" to email,
                    "memberUids" to FieldValue.arrayUnion(uid),
                    "lastInviteKey" to inviteKey,
                    "version" to FieldValue.increment(1L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            // Claim any pre-assigned groups
            val teacherSnap = try { teacherRef.get().await() } catch (_: Exception) { null }
            val teacherRecord = teacherSnap?.toObject(TeacherRecord::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
            teacherRecord?.assignedGroupIds?.forEach { gid ->
                try {
                    centerDoc(invite.centerId).collection("groups").document(gid).update(
                        mapOf(
                            "teacherUid" to uid,
                            "memberUids" to FieldValue.arrayUnion(uid),
                            "version" to FieldValue.increment(1L),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
                } catch (_: Exception) {}
            }

            // Update or create UserProfile pointing to this center
            val userRef = db.collection("users").document(uid)
            val userSnap = try { userRef.get().await() } catch (_: Exception) { null }
            if (userSnap != null && userSnap.exists()) {
                userRef.update(
                    mapOf(
                        "displayName" to invite.fullName.take(120),
                        "subject" to invite.subject.take(100),
                        "centerId" to invite.centerId,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                userRef.set(
                    mapOf(
                        "userId" to uid,
                        "email" to email,
                        "displayName" to invite.fullName.take(120),
                        "role" to UserRole.TEACHER.name,
                        "centerId" to invite.centerId,
                        "subject" to invite.subject.take(100),
                        "active" to true,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            Result.success(invite.copy(claimedUid = uid, claimedEmail = email))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            val msg = if (e is FirebaseFirestoreException && e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                "Login yoki kirish kodi noto'g'ri yoxud hisob bloklangan."
            } else {
                e.localizedMessage ?: "O'qituvchi kabinetiga kirishda xatolik."
            }
            Result.failure(IllegalStateException(msg, e))
        }
    }

    suspend fun verifyOrCreateAdminAccess(
        codeInput: String,
        createNewCenterName: String? = null
    ): Result<Pair<String, String>> {
        val cleanCode = PortalCredentialsGenerator.normalizeAdminCode(codeInput)
        if (!PortalCredentialsGenerator.isValidAdminCode(cleanCode)) {
            return Result.failure(IllegalArgumentException("Admin kodi kamida 4 ta belgidan iborat bo'lishi kerak."))
        }

        return try {
            val firebaseUser = auth.currentUser
                ?: throw IllegalStateException("Avval Google orqali tizimga kiring.")
            val displayName = firebaseUser.displayName
                ?.takeIf { it.isNotBlank() }
                ?: firebaseUser.email?.substringBefore("@")
                ?: "Administrator"

            // Admin center creation and code lookup are stored in Neon, not Firestore.
            val response = api.createOrJoinAdminCenter(
                centerName = createNewCenterName?.trim()?.takeIf { it.isNotBlank() },
                adminCode = cleanCode,
                fullName = displayName
            )
            val centerId = response.optString("center_id").trim()
            val adminKey = response.optString(
                "admin_code_hash",
                PortalCredentialsGenerator.computeAdminKey(cleanCode)
            ).trim()

            if (centerId.isBlank() || adminKey.isBlank()) {
                throw IllegalStateException("Server markaz ma'lumotlarini to'liq qaytarmadi. Qayta urinib ko'ring.")
            }
            Result.success(centerId to adminKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    e.localizedMessage ?: "Markazni Neon bazasida yaratishda xatolik yuz berdi.",
                    e
                )
            )
        }
    }

    suspend fun updateAdminAccessCode(center: TutoringCenter, newCodeInput: String): Result<String> {
        val cleanCode = PortalCredentialsGenerator.normalizeAdminCode(newCodeInput)
        if (!PortalCredentialsGenerator.isValidAdminCode(cleanCode)) {
            return Result.failure(IllegalArgumentException("Yangi Admin kodi kamida 4 ta belgidan iborat bo'lishi kerak."))
        }
        val newKey = PortalCredentialsGenerator.computeAdminKey(cleanCode)
        val path = "adminPortals/$newKey"
        return try {
            val uid = requireUserId()
            val nextAdmins = (center.adminUids + center.ownerUid + uid).distinct().take(20)
            val nextMembers = mergedMembers(center, uid)

            val newPortalRef = db.collection("adminPortals").document(newKey)
            val existingSnap = try { newPortalRef.get().await() } catch (_: Exception) { null }
            if (existingSnap != null && existingSnap.exists()) {
                val existingCenterId = existingSnap.getString("centerId").orEmpty()
                val existingOwnerUid = existingSnap.getString("ownerUid").orEmpty()
                // A code already assigned to another center must never be reassigned.
                if (existingCenterId != center.id || existingOwnerUid != center.ownerUid) {
                    return Result.failure(
                        IllegalArgumentException("Bu Admin kodi boshqa markazga biriktirilgan. Boshqa kod tanlang.")
                    )
                }
                newPortalRef.update(
                    mapOf(
                        "memberUids" to nextMembers,
                        "centerName" to center.name.take(120),
                        "active" to true,
                        "version" to FieldValue.increment(1L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                newPortalRef.set(
                    mapOf(
                        "ownerUid" to center.ownerUid,
                        "teacherUid" to uid,
                        "memberUids" to nextMembers,
                        "centerId" to center.id,
                        "centerName" to center.name.take(120),
                        "active" to true,
                        "version" to 1L,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            centerDoc(center.id).update(
                mapOf(
                    "adminCodeHash" to newKey,
                    "lastAdminKey" to newKey,
                    "adminUids" to nextAdmins,
                    "memberUids" to nextMembers,
                    "version" to center.version + 1L,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()

            if (center.adminCodeHash.matches(Regex("^[a-f0-9]{64}$")) && center.adminCodeHash != newKey) {
                try {
                    db.collection("adminPortals").document(center.adminCodeHash).delete().await()
                } catch (_: Exception) {}
            }

            Result.success(newKey)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    private suspend fun upsertUserProfileForCenter(
        uid: String,
        email: String,
        displayName: String,
        centerId: String,
        isBootstrappedEmail: Boolean
    ) {
        val userRef = db.collection("users").document(uid)
        val snap = try { userRef.get().await() } catch (_: Exception) { null }
        if (snap != null && snap.exists()) {
            userRef.update(
                mapOf(
                    "centerId" to centerId,
                    "displayName" to displayName.take(120),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        } else {
            userRef.set(
                mapOf(
                    "userId" to uid,
                    "email" to email,
                    "displayName" to displayName.take(120),
                    "role" to if (isBootstrappedEmail) UserRole.ADMIN.name else UserRole.TEACHER.name,
                    "centerId" to centerId,
                    "subject" to "Umumiy",
                    "active" to true,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
        }
    }

    private suspend fun syncCoAdminMembershipAcrossCenter(centerId: String, adminUid: String) {
        val subcollections = listOf(
            "teachers", "groups", "students", "attendance",
            "homework", "tests", "testAttempts", "payments", "notifications"
        )
        subcollections.forEach { sub ->
            try {
                val snap = centerDoc(centerId).collection(sub).get().await()
                snap.documents.forEach { doc ->
                    val members = (doc.get("memberUids") as? List<*>)?.filterIsInstance<String>().orEmpty()
                    if (adminUid !in members) {
                        try {
                            doc.reference.update(
                                mapOf(
                                    "memberUids" to FieldValue.arrayUnion(adminUid),
                                    "version" to FieldValue.increment(1L),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            ).await()
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }
    }

    suspend fun addOrUpdateGroup(
        center: TutoringCenter,
        existingGroup: StudyGroup?,
        name: String,
        subject: String,
        teacherName: String,
        scheduleDays: String,
        lessonTime: String,
        assignedTeacher: TeacherRecord? = null
    ): Result<Unit> {
        val id = existingGroup?.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/groups/$id"
        return try {
            val uid = requireUserId()
            val ref = centerDoc(center.id).collection("groups").document(id)
            val resolvedTeacherId = assignedTeacher?.id ?: existingGroup?.assignedTeacherId.orEmpty()
            val resolvedTeacherName = assignedTeacher?.fullName ?: teacherName.trim().take(120)
            val resolvedTeacherUid = when {
                assignedTeacher != null && assignedTeacher.isClaimedByTeacher() -> assignedTeacher.teacherUid
                existingGroup != null && existingGroup.teacherUid.isNotBlank() -> existingGroup.teacherUid
                else -> uid
            }
            val resolvedMembers = mergedMembers(center, resolvedTeacherUid)

            if (existingGroup == null) {
                val payload = mapOf(
                    "ownerUid" to center.ownerUid,
                    "teacherUid" to resolvedTeacherUid,
                    "memberUids" to resolvedMembers,
                    "name" to name.trim().take(100),
                    "subject" to subject.trim().take(100),
                    "teacherName" to resolvedTeacherName,
                    "scheduleDays" to scheduleDays.trim().take(100),
                    "lessonTime" to lessonTime.trim().take(50),
                    "assignedTeacherId" to resolvedTeacherId,
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.set(payload).await()
            } else {
                checkOptimisticVersion(path, id, existingGroup.version, "Guruh: $name")
                ref.update(
                    mapOf(
                        "teacherUid" to resolvedTeacherUid,
                        "memberUids" to resolvedMembers,
                        "name" to name.trim().take(100),
                        "subject" to subject.trim().take(100),
                        "teacherName" to resolvedTeacherName,
                        "scheduleDays" to scheduleDays.trim().take(100),
                        "lessonTime" to lessonTime.trim().take(50),
                        "assignedTeacherId" to resolvedTeacherId,
                        "version" to existingGroup.version + 1L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun addOrUpdateStudent(
        center: TutoringCenter,
        existingStudent: StudentRecord?,
        fullName: String,
        phone: String,
        parentPhone: String,
        group: StudyGroup?,
        subject: String,
        enrolledDate: String,
        monthlyFee: Double,
        discountPercent: Double,
        portalLogin: String = "",
        portalCode: String = ""
    ): Result<StudentRecord> {
        val id = existingStudent?.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/students/$id"
        return try {
            val uid = requireUserId()
            val ref = centerDoc(center.id).collection("students").document(id)
            val resolvedGroupId = group?.id.orEmpty()
            val resolvedGroupName = group?.name ?: existingStudent?.groupName.orEmpty().ifBlank { "Guruhsiz" }
            val resolvedSubject = subject.trim().ifBlank { group?.subject.orEmpty().ifBlank { "Umumiy" } }
            val resolvedTeacherUid = group?.teacherUid?.takeIf {
                it.isNotBlank() && !it.startsWith("pending_") && !it.startsWith("teacher_")
            } ?: uid
            val resolvedMembers = mergedMembers(center, resolvedTeacherUid)

            val generated = PortalCredentialsGenerator.generateForStudent(fullName)
            val finalLogin = PortalCredentialsGenerator.normalizeLogin(portalLogin)
                .ifBlank { existingStudent?.portalLogin?.takeIf { it.isNotBlank() } ?: generated.login }
                .take(64)
            val finalCode = PortalCredentialsGenerator.normalizeCode(portalCode)
                .ifBlank { existingStudent?.portalCode?.takeIf { it.isNotBlank() } ?: generated.code }
                .take(32)
            val finalPortalKey = PortalCredentialsGenerator.computePortalKey(finalLogin, finalCode)

            val savedVersion = if (existingStudent == null) 1L else existingStudent.version + 1L

            if (existingStudent == null) {
                val payload = mapOf(
                    "ownerUid" to center.ownerUid,
                    "teacherUid" to resolvedTeacherUid,
                    "memberUids" to resolvedMembers,
                    "fullName" to fullName.trim().take(120),
                    "phone" to phone.trim().take(40),
                    "parentPhone" to parentPhone.trim().take(40),
                    "groupId" to resolvedGroupId,
                    "groupName" to resolvedGroupName,
                    "subject" to resolvedSubject.take(100),
                    "enrolledDate" to enrolledDate.trim().take(32),
                    "monthlyFee" to monthlyFee.coerceAtLeast(0.0),
                    "discountPercent" to discountPercent.coerceIn(0.0, 100.0),
                    "portalLogin" to finalLogin,
                    "portalCode" to finalCode,
                    "portalKey" to finalPortalKey,
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                ref.set(payload).await()
            } else {
                checkOptimisticVersion(path, id, existingStudent.version, "O'quvchi: $fullName")
                ref.update(
                    mapOf(
                        "teacherUid" to resolvedTeacherUid,
                        "memberUids" to resolvedMembers,
                        "fullName" to fullName.trim().take(120),
                        "phone" to phone.trim().take(40),
                        "parentPhone" to parentPhone.trim().take(40),
                        "groupId" to resolvedGroupId,
                        "groupName" to resolvedGroupName,
                        "subject" to resolvedSubject.take(100),
                        "enrolledDate" to enrolledDate.trim().take(32),
                        "monthlyFee" to monthlyFee.coerceAtLeast(0.0),
                        "discountPercent" to discountPercent.coerceIn(0.0, 100.0),
                        "portalLogin" to finalLogin,
                        "portalCode" to finalCode,
                        "portalKey" to finalPortalKey,
                        "version" to savedVersion,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()

                val oldKey = existingStudent.portalKey
                if (oldKey.isNotBlank() && oldKey != finalPortalKey && oldKey.matches(Regex("^[a-f0-9]{64}$"))) {
                    try {
                        db.collection("parentPortals").document(oldKey).delete().await()
                    } catch (_: Exception) {
                        // Non-fatal cleanup
                    }
                }
            }

            Result.success(
                StudentRecord(
                    id = id,
                    ownerUid = existingStudent?.ownerUid?.ifBlank { center.ownerUid } ?: center.ownerUid,
                    teacherUid = existingStudent?.teacherUid?.ifBlank { uid } ?: uid,
                    memberUids = existingStudent?.memberUids?.ifEmpty { resolvedMembers } ?: resolvedMembers,
                    fullName = fullName.trim().take(120),
                    phone = phone.trim().take(40),
                    parentPhone = parentPhone.trim().take(40),
                    groupId = resolvedGroupId,
                    groupName = resolvedGroupName,
                    subject = resolvedSubject.take(100),
                    enrolledDate = enrolledDate.trim().take(32),
                    monthlyFee = monthlyFee.coerceAtLeast(0.0),
                    discountPercent = discountPercent.coerceIn(0.0, 100.0),
                    portalLogin = finalLogin,
                    portalCode = finalCode,
                    portalKey = finalPortalKey,
                    version = savedVersion
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteStudent(center: TutoringCenter, studentId: String, portalKey: String = ""): Result<Unit> {
        val path = "centers/${center.id}/students/$studentId"
        return try {
            requireUserId()
            centerDoc(center.id).collection("students").document(studentId).delete().await()
            if (portalKey.isNotBlank() && portalKey.matches(Regex("^[a-f0-9]{64}$"))) {
                try {
                    db.collection("parentPortals").document(portalKey).delete().await()
                } catch (_: Exception) {
                    // Best effort cleanup
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    suspend fun syncParentPortalSnapshot(
        center: TutoringCenter,
        student: StudentRecord,
        analytics: StudentAnalytics,
        teacherName: String,
        attempts: List<TestAttempt>,
        attendance: List<AttendanceRecord>,
        homework: List<HomeworkRecord>,
        payments: List<PaymentRecord>,
        notifications: List<NotificationRecord>
    ): Result<Unit> {
        val portalKey = student.portalKey.takeIf { it.matches(Regex("^[a-f0-9]{64}$")) }
            ?: run {
                if (student.portalLogin.isBlank() || student.portalCode.isBlank()) {
                    return Result.success(Unit)
                }
                PortalCredentialsGenerator.computePortalKey(student.portalLogin, student.portalCode)
            }
        val path = "parentPortals/$portalKey"
        return try {
            val uid = requireUserId()
            val ref = db.collection("parentPortals").document(portalKey)

            val stuAttempts = attempts.filter { it.studentId == student.id }.sortedByDescending { it.submittedAtEpoch }
            val stuAttendance = attendance.filter { it.studentId == student.id }.sortedByDescending { it.date }
            val stuHomework = homework.filter { it.studentId == student.id }.sortedByDescending { it.assignedDate }
            val stuPayments = payments.filter { it.studentId == student.id }.sortedByDescending { it.paymentDate }
            val stuAlerts = notifications
                .filter { it.studentId == student.id || it.studentId.isBlank() }
                .sortedByDescending { it.createdAtEpoch }

            val scoresHistory = stuAttempts.sortedBy { it.submittedAtEpoch }
                .takeLast(30)
                .map { it.percentage.coerceIn(0.0, 100.0) }

            val testsJson = JSONArray(
                stuAttempts.take(12).map { a ->
                    JSONObject().apply {
                        put("title", a.testTitle)
                        put("mode", a.modeEnum().labelUz)
                        put("correct", a.correctCount)
                        put("total", a.correctCount + a.wrongCount)
                        put("pct", a.percentage)
                        put("theta", a.raschTheta)
                        put("wrong", a.wrongQuestions.joinToString(", "))
                        put("epoch", a.submittedAtEpoch)
                    }
                }
            ).toString().take(14800)

            val attJson = JSONArray(
                stuAttendance.take(15).map { att ->
                    JSONObject().apply {
                        put("date", att.date)
                        put("status", att.statusEnum().labelUz)
                        put("statusKey", att.status)
                        put("note", att.note)
                    }
                }
            ).toString().take(14800)

            val hwJson = JSONArray(
                stuHomework.take(12).map { hw ->
                    JSONObject().apply {
                        put("date", hw.assignedDate)
                        put("title", hw.title)
                        put("status", hw.statusEnum().labelUz)
                        put("statusKey", hw.completionStatus)
                        put("score", hw.readinessScore)
                        put("comment", hw.teacherComment)
                    }
                }
            ).toString().take(14800)

            val payJson = JSONArray(
                stuPayments.take(12).map { p ->
                    JSONObject().apply {
                        put("date", p.paymentDate)
                        put("month", p.monthKey)
                        put("amount", p.paidAmount)
                        put("debt", p.debtAmount)
                        put("type", p.typeEnum().labelUz)
                        put("note", p.note)
                    }
                }
            ).toString().take(14800)

            val alertJson = JSONArray(
                stuAlerts.take(10).map { n ->
                    JSONObject().apply {
                        put("type", n.typeEnum().labelUz)
                        put("title", n.title)
                        put("message", n.message)
                        put("epoch", n.createdAtEpoch)
                    }
                }
            ).toString().take(14800)

            val resolvedMembers = student.memberUids.ifEmpty { center.memberUids }.ifEmpty { listOf(uid) }
            val resolvedTeacherUid = student.teacherUid.ifBlank { uid }
            val resolvedOwnerUid = student.ownerUid.ifBlank { center.ownerUid }.ifBlank { uid }

            val existingSnap = try { ref.get().await() } catch (_: Exception) { null }
            val commonFields = mapOf(
                "teacherUid" to resolvedTeacherUid,
                "memberUids" to resolvedMembers,
                "centerName" to center.name.trim().ifBlank { "Ta'lim Nazorati Markazi" }.take(120),
                "studentName" to student.fullName.trim().ifBlank { "O'quvchi" }.take(120),
                "groupName" to student.groupName.trim().ifBlank { "Guruhsiz" }.take(100),
                "subject" to student.subject.trim().ifBlank { "Umumiy" }.take(100),
                "teacherName" to teacherName.trim().take(120),
                "enrolledDate" to student.enrolledDate.trim().take(32),
                "portalLogin" to student.portalLogin.trim().ifBlank { "oquvchi" }.take(64),
                "parentPortalEnabled" to center.parentPortalEnabled,
                "overallRatingScore" to analytics.overallRatingScore.coerceIn(0.0, 100.0),
                "averageTestPercent" to analytics.averageTestPercent.coerceIn(0.0, 100.0),
                "attendancePercent" to analytics.attendancePercent.coerceIn(0.0, 100.0),
                "homeworkCompletionPercent" to analytics.homeworkCompletionPercent.coerceIn(0.0, 100.0),
                "averageReadinessScore" to analytics.averageReadinessScore.coerceIn(0.0, 100.0),
                "raschTheta" to (analytics.raschTheta ?: 0.0),
                "hasRaschTheta" to (analytics.raschTheta != null),
                "raschLevelUz" to analytics.raschLevelUz.take(80),
                "presentCount" to analytics.presentCount.toLong().coerceAtLeast(0L),
                "absentCount" to analytics.absentCount.toLong().coerceAtLeast(0L),
                "lateCount" to analytics.lateCount.toLong().coerceAtLeast(0L),
                "excusedCount" to analytics.excusedCount.toLong().coerceAtLeast(0L),
                "currentMonthDue" to analytics.currentMonthDue.coerceAtLeast(0.0),
                "currentMonthPaid" to analytics.currentMonthPaid.coerceAtLeast(0.0),
                "currentMonthDebt" to analytics.currentMonthDebt.coerceAtLeast(0.0),
                "testScoresHistory" to scoresHistory,
                "recentTestsJson" to testsJson,
                "recentAttendanceJson" to attJson,
                "recentHomeworkJson" to hwJson,
                "recentPaymentsJson" to payJson,
                "recentAlertsJson" to alertJson,
                "updatedAt" to FieldValue.serverTimestamp()
            )

            if (existingSnap != null && existingSnap.exists()) {
                val nextVersion = (existingSnap.getLong("version") ?: 1L) + 1L
                ref.update(commonFields + ("version" to nextVersion)).await()
            } else {
                val createPayload = commonFields + mapOf(
                    "ownerUid" to resolvedOwnerUid,
                    "centerId" to center.id,
                    "studentId" to student.id,
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp()
                )
                ref.set(createPayload).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    fun observeParentPortal(portalKey: String): Flow<ParentPortalSnapshot?> = flow {
        val uid = auth.currentUser?.uid
        if (uid.isNullOrBlank() || !portalKey.matches(Regex("^[a-f0-9]{64}$"))) {
            emit(null)
            return@flow
        }
        val path = "parentPortals/$portalKey"
        emitAll(
            db.collection("parentPortals").document(portalKey)
                .snapshots()
                .map { snap ->
                    snap.toObject(ParentPortalSnapshot::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                }
                .catch { error ->
                    val fsError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (fsError == null && error is CancellationException) throw error
                    val toLog = fsError ?: (error as? Exception)
                    if (toLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(toLog, OperationType.GET, path)
                    }
                    throw error
                }
        )
    }

    suspend fun verifyParentPortal(login: String, code: String): Result<Pair<String, ParentPortalSnapshot>> {
        val cleanLogin = PortalCredentialsGenerator.normalizeLogin(login)
        val cleanCode = PortalCredentialsGenerator.normalizeCode(code)
        if (cleanLogin.isBlank() || cleanCode.isBlank()) {
            return Result.failure(IllegalArgumentException("Login va kirish kodini kiriting."))
        }
        val portalKey = PortalCredentialsGenerator.computePortalKey(cleanLogin, cleanCode)
        val path = "parentPortals/$portalKey"
        return try {
            // Re-enable Firestore networking after lifecycle changes or a prior offline state.
            // Parent portal sign-in must not rely on the teacher flow having enabled the network.
            requireUserId()
            val snap = getOnlineDocument(path)
            if (!snap.exists()) {
                return Result.failure(IllegalArgumentException("Login yoki kirish kodi noto'g'ri. O'qituvchingizdan tekshiring."))
            }
            val portal = snap.toObject(ParentPortalSnapshot::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                ?: return Result.failure(IllegalStateException("Kabinet ma'lumotlari o'qilmadi."))
            if (!portal.parentPortalEnabled) {
                return Result.failure(IllegalStateException("Ushbu o'quv markazida ota-ona kabineti vaqtincha o'chirilgan."))
            }
            Result.success(portalKey to portal)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            val firestoreError = generateSequence<Throwable>(e) { it.cause }
                .filterIsInstance<FirebaseFirestoreException>()
                .firstOrNull()
            val rootMessage = generateSequence<Throwable>(e) { it.cause }
                .firstOrNull { it.message?.isNotBlank() == true }?.message.orEmpty()
            val msg = when {
                firestoreError?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                    "Firebase ruxsat bermadi (PERMISSION_DENIED). Login/kod va Firestore qoidalarini tekshirish kerak."
                firestoreError?.code == FirebaseFirestoreException.Code.UNAVAILABLE ||
                    rootMessage.contains("client is offline", ignoreCase = true) ->
                    "Firestore tarmoq xatosi (" + (firestoreError?.code?.name ?: "UNAVAILABLE") + "). Telefon interneti bor, ammo Firebase serveriga ulanish amalga oshmadi. Tafsilot: " + rootMessage.take(180)
                else ->
                    "Firestore xatosi (" + (firestoreError?.code?.name ?: "UNKNOWN") + "): " + rootMessage.take(180).ifBlank { "Kabinetga kirishda xatolik yuz berdi." }
            }
            Result.failure(IllegalStateException(msg, e))
        }
    }

    suspend fun recordAttendance(
        center: TutoringCenter,
        student: StudentRecord,
        date: String,
        status: AttendanceStatus,
        note: String,
        existingRecord: AttendanceRecord?
    ): Result<Unit> {
        val docId = existingRecord?.id?.takeIf { it.isNotBlank() }
            ?: "${student.id}_${date.replace("-", "")}"
        val path = "centers/${center.id}/attendance/$docId"
        return try {
            val uid = requireUserId()
            val ref = centerDoc(center.id).collection("attendance").document(docId)
            val monthKey = date.take(7)
            if (existingRecord == null) {
                val payload = mapOf(
                    "ownerUid" to center.ownerUid,
                    "teacherUid" to uid,
                    "memberUids" to mergedMembers(center, uid),
                    "studentId" to student.id,
                    "groupId" to student.groupId,
                    "date" to date,
                    "monthKey" to monthKey,
                    "status" to status.name,
                    "note" to note.trim().take(300),
                    "version" to 1L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                ).filterValues { it != "" || it == note }
                ref.set(payload).await()
            } else {
                ref.update(
                    mapOf(
                        "status" to status.name,
                        "note" to note.trim().take(300),
                        "version" to existingRecord.version + 1L,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun saveHomework(
        center: TutoringCenter,
        student: StudentRecord,
        assignedDate: String,
        title: String,
        content: String,
        status: HomeworkStatus,
        readinessScore: Int,
        comment: String
    ): Result<Unit> {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/homework/$id"
        return try {
            val uid = requireUserId()
            val payload = mapOf(
                "ownerUid" to center.ownerUid,
                "teacherUid" to uid,
                "memberUids" to mergedMembers(center, uid),
                "studentId" to student.id,
                "groupId" to student.groupId,
                "assignedDate" to assignedDate,
                "title" to title.trim().take(150),
                "content" to content.trim().take(1000),
                "completionStatus" to status.name,
                "readinessScore" to readinessScore.coerceIn(0, 100).toLong(),
                "teacherComment" to comment.trim().take(500),
                "version" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            centerDoc(center.id).collection("homework").document(id).set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun saveTest(
        center: TutoringCenter,
        title: String,
        subject: String,
        groupId: String,
        durationMinutes: Int,
        questions: List<TestQuestion>
    ): Result<Unit> {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/tests/$id"
        return try {
            val uid = requireUserId()
            val qMaps = questions.mapIndexed { idx, q ->
                mapOf(
                    "index" to (idx + 1).toLong(),
                    "text" to q.text.trim(),
                    "optionA" to q.optionA.trim(),
                    "optionB" to q.optionB.trim(),
                    "optionC" to q.optionC.trim(),
                    "optionD" to q.optionD.trim(),
                    "correctOption" to q.correctOption.trim().uppercase(),
                    "anchorId" to q.anchorId.trim()
                )
            }
            val anchorCalibrated = questions.any { it.anchorId.isNotBlank() }
            val payload = mapOf(
                "ownerUid" to center.ownerUid,
                "teacherUid" to uid,
                "memberUids" to mergedMembers(center, uid),
                "title" to title.trim().take(160),
                "subject" to subject.trim().take(100),
                "groupId" to groupId,
                "durationMinutes" to durationMinutes.coerceIn(1, 360).toLong(),
                "questionCount" to qMaps.size.toLong(),
                "questions" to qMaps,
                "anchorCalibrated" to anchorCalibrated,
                "version" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            centerDoc(center.id).collection("tests").document(id).set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun submitTestAttempt(
        center: TutoringCenter,
        attemptKey: String,
        test: AssessmentTest,
        student: StudentRecord,
        mode: TestMode,
        answers: List<String>,
        uncertainQuestions: List<Int>,
        raschTheta: Double,
        raschSe: Double
    ): Result<TestAttempt> {
        val safeKey = attemptKey.replace(Regex("[^a-zA-Z0-9_-]"), "").ifBlank {
            UUID.randomUUID().toString().replace("-", "").take(24)
        }
        val path = "centers/${center.id}/testAttempts/$safeKey"
        return try {
            val uid = requireUserId()
            val ref = centerDoc(center.id).collection("testAttempts").document(safeKey)

            // Prevent duplicate submission for the same attemptKey
            val existingSnap = try { ref.get().await() } catch (_: Exception) { null }
            if (existingSnap != null && existingSnap.exists()) {
                val existingAttempt = existingSnap.toObject(TestAttempt::class.java, DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
                if (existingAttempt != null) {
                    return Result.success(existingAttempt)
                }
            }

            val sortedQuestions = test.questions.sortedBy { it.index }
            var correctCount = 0
            val wrongIndices = mutableListOf<Long>()
            sortedQuestions.forEachIndexed { idx, q ->
                val given = answers.getOrNull(idx)?.trim()?.uppercase() ?: ""
                if (given == q.correctOption.trim().uppercase()) {
                    correctCount++
                } else {
                    wrongIndices += q.index
                }
            }
            val total = sortedQuestions.size.coerceAtLeast(1)
            val wrongCount = total - correctCount
            val pct = (correctCount.toDouble() / total.toDouble()) * 100.0
            val nowEpoch = System.currentTimeMillis() / 1000L

            val payload = mapOf(
                "ownerUid" to center.ownerUid,
                "teacherUid" to uid,
                "memberUids" to mergedMembers(center, uid),
                "attemptKey" to safeKey,
                "testId" to test.id,
                "testTitle" to test.title,
                "studentId" to student.id,
                "groupId" to student.groupId,
                "mode" to mode.name,
                "answers" to answers,
                "correctCount" to correctCount.toLong(),
                "wrongCount" to wrongCount.toLong(),
                "percentage" to pct,
                "wrongQuestions" to wrongIndices,
                "uncertainQuestions" to uncertainQuestions.map { it.toLong() },
                "raschTheta" to raschTheta,
                "raschSe" to raschSe,
                "submittedAtEpoch" to nowEpoch,
                "version" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            ref.set(payload).await()

            val attempt = TestAttempt(
                id = safeKey,
                ownerUid = center.ownerUid,
                teacherUid = uid,
                memberUids = center.memberUids,
                attemptKey = safeKey,
                testId = test.id,
                testTitle = test.title,
                studentId = student.id,
                groupId = student.groupId,
                mode = mode.name,
                answers = answers,
                correctCount = correctCount.toLong(),
                wrongCount = wrongCount.toLong(),
                percentage = pct,
                wrongQuestions = wrongIndices,
                uncertainQuestions = uncertainQuestions.map { it.toLong() },
                raschTheta = raschTheta,
                raschSe = raschSe,
                submittedAtEpoch = nowEpoch
            )
            Result.success(attempt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun recordPayment(
        center: TutoringCenter,
        student: StudentRecord,
        monthKey: String,
        paidAmount: Double,
        alreadyPaidThisMonth: Double,
        paymentDate: String,
        paymentType: PaymentType,
        note: String
    ): Result<Unit> {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/payments/$id"
        return try {
            val uid = requireUserId()
            val discountAmount = student.monthlyFee * (student.discountPercent.coerceIn(0.0, 100.0) / 100.0)
            val netFee = (student.monthlyFee - discountAmount).coerceAtLeast(0.0)
            val newDebt = (netFee - (alreadyPaidThisMonth + paidAmount)).coerceAtLeast(0.0)
            val payload = mapOf(
                "ownerUid" to center.ownerUid,
                "teacherUid" to uid,
                "memberUids" to mergedMembers(center, uid),
                "studentId" to student.id,
                "studentName" to student.fullName,
                "monthKey" to monthKey,
                "monthlyFee" to student.monthlyFee,
                "discountAmount" to discountAmount,
                "paidAmount" to paidAmount.coerceAtLeast(0.0),
                "debtAmount" to newDebt,
                "paymentDate" to paymentDate,
                "paymentType" to paymentType.name,
                "note" to note.trim().take(300),
                "version" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            centerDoc(center.id).collection("payments").document(id).set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun createNotification(
        center: TutoringCenter,
        studentId: String,
        studentName: String,
        type: NotificationType,
        title: String,
        message: String,
        sentTelegram: Boolean
    ): Result<Unit> {
        val id = UUID.randomUUID().toString().replace("-", "").take(20)
        val path = "centers/${center.id}/notifications/$id"
        return try {
            val uid = requireUserId()
            val payload = mapOf(
                "ownerUid" to center.ownerUid,
                "teacherUid" to uid,
                "memberUids" to mergedMembers(center, uid),
                "studentId" to studentId,
                "studentName" to studentName.take(120),
                "type" to type.name,
                "title" to title.trim().take(160),
                "message" to message.trim().take(800),
                "read" to false,
                "sentTelegram" to sentTelegram,
                "createdAtEpoch" to (System.currentTimeMillis() / 1000L),
                "version" to 1L,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            centerDoc(center.id).collection("notifications").document(id).set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    suspend fun markNotificationRead(center: TutoringCenter, notification: NotificationRecord): Result<Unit> {
        val path = "centers/${center.id}/notifications/${notification.id}"
        return try {
            requireUserId()
            centerDoc(center.id).collection("notifications").document(notification.id).update(
                mapOf(
                    "read" to true,
                    "version" to notification.version + 1L,
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun saveLocalBackupSnapshot(
        center: TutoringCenter,
        groups: List<StudyGroup>,
        students: List<StudentRecord>,
        tests: List<AssessmentTest>,
        attempts: List<TestAttempt>,
        payments: List<PaymentRecord>
    ): String {
        val root = JSONObject().apply {
            put("centerName", center.name)
            put("exportedAt", System.currentTimeMillis())
            put("groups", JSONArray(groups.map {
                JSONObject().apply {
                    put("id", it.id)
                    put("name", it.name)
                    put("subject", it.subject)
                    put("teacherName", it.teacherName)
                    put("scheduleDays", it.scheduleDays)
                    put("lessonTime", it.lessonTime)
                }
            }))
            put("students", JSONArray(students.map {
                JSONObject().apply {
                    put("id", it.id)
                    put("fullName", it.fullName)
                    put("phone", it.phone)
                    put("parentPhone", it.parentPhone)
                    put("groupName", it.groupName)
                    put("subject", it.subject)
                    put("monthlyFee", it.monthlyFee)
                    put("discountPercent", it.discountPercent)
                }
            }))
            put("testsCount", tests.size)
            put("attemptsCount", attempts.size)
            put("paymentsCount", payments.size)
        }.toString(2)

        localDb.maintenanceDao().saveBackup(
            LocalBackupEntity(
                backupKey = "latest",
                jsonPayload = root,
                itemCount = groups.size + students.size + tests.size + attempts.size + payments.size
            )
        )
        return root
    }
}
