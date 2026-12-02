package com.example.domain.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

enum class UserRole(val labelUz: String) {
    ADMIN("Administrator"),
    TEACHER("O'qituvchi")
}

enum class AttendanceStatus(val labelUz: String, val shortUz: String) {
    KELDI("Keldi", "Keldi"),
    KELMADI("Kelmadi", "Kelmadi"),
    KECHIKDI("Kechikdi", "Kechikdi"),
    SABABLI("Sababli kelmadi", "Sababli")
}

enum class HomeworkStatus(val labelUz: String) {
    BAJARILDI("Bajarildi"),
    QISMAN("Qisman bajarildi"),
    BAJARILMADI("Bajarilmadi")
}

enum class TestMode(val labelUz: String) {
    ONLAYN("Onlayn test"),
    QOGOZ_OMR("Qog'oz test (OMR)")
}

enum class PaymentType(val labelUz: String) {
    TOLIQ("To'liq to'lov"),
    QISMAN("Qisman to'lov"),
    OLDINDAN("Oldindan to'lov")
}

enum class NotificationType(val labelUz: String) {
    DAVOMAT("Davomat"),
    VAZIFA("Uy vazifasi"),
    TEST("Test natijasi"),
    TOLOV_MUDDAT("To'lov muddati"),
    QARZDORLIK("Qarzdorlik")
}

enum class ReportKind(val titleUz: String, val subtitleUz: String) {
    OQUVCHILAR("O'quvchilar hisoboti", "Barcha o'quvchilar va guruh ma'lumotlari"),
    DAVOMAT("Davomat hisoboti", "Oylik davomat foizi, kelmagan va kechikkan darslar"),
    VAZIFALAR("Uy vazifalari hisoboti", "Vazifa bajarish foizi va tayyorgarlik ballari"),
    TESTLAR("Test natijalari", "Onlayn va OMR testlar bo'yicha natijalar"),
    RASCH("Rasch tahlili", "Theta, qiyinlik darajasi, Infit/Outfit MNSQ"),
    REYTING("O'quvchilar reytingi", "Umumiy rivojlanish reytingi va akademik ballar"),
    OYLIK_TOLOVLAR("Oylik to'lovlar", "Oylik tushumlar va to'lov tarixi"),
    QARZDORLAR("Qarzdorlar hisoboti", "Qarzdor o'quvchilar va qolgan summalar"),
    UMUMIY_MOLIYA("Umumiy moliyaviy hisobot", "Jami reja, chegirma, tushum va qarzdorlik")
}

@Keep
@IgnoreExtraProperties
data class UserProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val email: String = "",
    val displayName: String = "",
    val role: String = UserRole.TEACHER.name,
    val centerId: String = "",
    val subject: String = "",
    val active: Boolean = true,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun roleEnum(): UserRole = UserRole.entries.firstOrNull { it.name == role } ?: UserRole.TEACHER
}

@Keep
@IgnoreExtraProperties
data class TutoringCenter(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val name: String = "Ta'lim Nazorati Markazi",
    val memberUids: List<String> = emptyList(),
    val adminUids: List<String> = emptyList(),
    val adminCodeHash: String = "",
    val lastAdminKey: String = "",
    val testWeight: Long = 50L,
    val attendanceWeight: Long = 25L,
    val homeworkWeight: Long = 25L,
    val parentPortalEnabled: Boolean = true,
    val lastInviteKey: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class AdminPortal(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val centerId: String = "",
    val centerName: String = "",
    val active: Boolean = true,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class TeacherRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val fullName: String = "",
    val email: String = "",
    val phone: String = "",
    val subject: String = "",
    val active: Boolean = true,
    val portalLogin: String = "",
    val portalCode: String = "",
    val inviteKey: String = "",
    val lastInviteKey: String = "",
    val assignedGroupIds: List<String> = emptyList(),
    val canManageStudents: Boolean = true,
    val canManageTests: Boolean = true,
    val canManagePayments: Boolean = false,
    val salaryPercent: Double = 40.0,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun isClaimedByTeacher(): Boolean =
        teacherUid.isNotBlank() && !teacherUid.startsWith("pending_") && !teacherUid.startsWith("teacher_")
}

@Keep
@IgnoreExtraProperties
data class TeacherInvite(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val centerId: String = "",
    val centerName: String = "",
    val teacherRecordId: String = "",
    val fullName: String = "",
    val phone: String = "",
    val subject: String = "",
    val portalLogin: String = "",
    val active: Boolean = true,
    val claimedUid: String = "",
    val claimedEmail: String = "",
    val canManageStudents: Boolean = true,
    val canManageTests: Boolean = true,
    val canManagePayments: Boolean = false,
    val salaryPercent: Double = 40.0,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class StudyGroup(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val name: String = "",
    val subject: String = "",
    val teacherName: String = "",
    val scheduleDays: String = "",
    val lessonTime: String = "",
    val assignedTeacherId: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class StudentRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val fullName: String = "",
    val phone: String = "",
    val parentPhone: String = "",
    val groupId: String = "",
    val groupName: String = "",
    val subject: String = "",
    val enrolledDate: String = "",
    val monthlyFee: Double = 0.0,
    val discountPercent: Double = 0.0,
    val portalLogin: String = "",
    val portalCode: String = "",
    val portalKey: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun netMonthlyFee(): Double = (monthlyFee * (1.0 - (discountPercent.coerceIn(0.0, 100.0) / 100.0)))
}

@Keep
@IgnoreExtraProperties
data class ScoreRecord(
    val id: String = "",
    val studentId: String = "",
    val groupId: String = "",
    val points: Double = 0.0,
    val reason: String = "",
    val createdAt: String = ""
)

@Keep
@IgnoreExtraProperties
data class AttendanceRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val studentId: String = "",
    val groupId: String = "",
    val date: String = "",
    val monthKey: String = "",
    val status: String = AttendanceStatus.KELDI.name,
    val note: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun statusEnum(): AttendanceStatus =
        AttendanceStatus.entries.firstOrNull { it.name == status } ?: AttendanceStatus.KELDI
}

@Keep
@IgnoreExtraProperties
data class HomeworkRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val studentId: String = "",
    val groupId: String = "",
    val assignedDate: String = "",
    val title: String = "",
    val content: String = "",
    val completionStatus: String = HomeworkStatus.BAJARILDI.name,
    val readinessScore: Long = 100L,
    val teacherComment: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun statusEnum(): HomeworkStatus =
        HomeworkStatus.entries.firstOrNull { it.name == completionStatus } ?: HomeworkStatus.BAJARILDI
}

@Keep
@IgnoreExtraProperties
data class TestQuestion(
    val index: Long = 1L,
    val text: String = "",
    val optionA: String = "",
    val optionB: String = "",
    val optionC: String = "",
    val optionD: String = "",
    val correctOption: String = "A",
    val anchorId: String = ""
)

@Keep
@IgnoreExtraProperties
data class AssessmentTest(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val title: String = "",
    val subject: String = "",
    val groupId: String = "",
    val durationMinutes: Long = 30L,
    val questionCount: Long = 0L,
    val questions: List<TestQuestion> = emptyList(),
    val anchorCalibrated: Boolean = false,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class TestAttempt(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val attemptKey: String = "",
    val testId: String = "",
    val testTitle: String = "",
    val studentId: String = "",
    val groupId: String = "",
    val mode: String = TestMode.ONLAYN.name,
    val answers: List<String> = emptyList(),
    val correctCount: Long = 0L,
    val wrongCount: Long = 0L,
    val percentage: Double = 0.0,
    val wrongQuestions: List<Long> = emptyList(),
    val uncertainQuestions: List<Long> = emptyList(),
    val raschTheta: Double = 0.0,
    val raschSe: Double = 0.0,
    val submittedAtEpoch: Long = 0L,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun modeEnum(): TestMode = TestMode.entries.firstOrNull { it.name == mode } ?: TestMode.ONLAYN
}

@Keep
@IgnoreExtraProperties
data class PaymentRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val studentId: String = "",
    val studentName: String = "",
    val monthKey: String = "",
    val monthlyFee: Double = 0.0,
    val discountAmount: Double = 0.0,
    val paidAmount: Double = 0.0,
    val debtAmount: Double = 0.0,
    val paymentDate: String = "",
    val paymentType: String = PaymentType.TOLIQ.name,
    val note: String = "",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun typeEnum(): PaymentType = PaymentType.entries.firstOrNull { it.name == paymentType } ?: PaymentType.TOLIQ
}

@Keep
@IgnoreExtraProperties
data class NotificationRecord(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val studentId: String = "",
    val studentName: String = "",
    val type: String = NotificationType.TEST.name,
    val title: String = "",
    val message: String = "",
    val read: Boolean = false,
    val sentTelegram: Boolean = false,
    val createdAtEpoch: Long = 0L,
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
) {
    fun typeEnum(): NotificationType =
        NotificationType.entries.firstOrNull { it.name == type } ?: NotificationType.TEST
}

@Keep
@IgnoreExtraProperties
data class ParentPortalSnapshot(
    @DocumentId val id: String = "",
    val ownerUid: String = "",
    val teacherUid: String = "",
    val memberUids: List<String> = emptyList(),
    val centerId: String = "",
    val centerName: String = "",
    val studentId: String = "",
    val studentName: String = "",
    val groupName: String = "",
    val subject: String = "",
    val teacherName: String = "",
    val enrolledDate: String = "",
    val portalLogin: String = "",
    val parentPortalEnabled: Boolean = true,
    val overallRatingScore: Double = 0.0,
    val averageTestPercent: Double = 0.0,
    val attendancePercent: Double = 0.0,
    val homeworkCompletionPercent: Double = 0.0,
    val averageReadinessScore: Double = 0.0,
    val raschTheta: Double = 0.0,
    val hasRaschTheta: Boolean = false,
    val raschLevelUz: String = "",
    val presentCount: Long = 0L,
    val absentCount: Long = 0L,
    val lateCount: Long = 0L,
    val excusedCount: Long = 0L,
    val currentMonthDue: Double = 0.0,
    val currentMonthPaid: Double = 0.0,
    val currentMonthDebt: Double = 0.0,
    val testScoresHistory: List<Double> = emptyList(),
    val recentTestsJson: String = "[]",
    val recentAttendanceJson: String = "[]",
    val recentHomeworkJson: String = "[]",
    val recentPaymentsJson: String = "[]",
    val recentAlertsJson: String = "[]",
    val version: Long = 1L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

// Derived Analytics Models
data class StudentAnalytics(
    val student: StudentRecord,
    val averageTestPercent: Double,
    val academicKnowledgeScore: Double,
    val attendancePercent: Double,
    val presentCount: Int,
    val absentCount: Int,
    val lateCount: Int,
    val excusedCount: Int,
    val homeworkCompletionPercent: Double,
    val averageReadinessScore: Double,
    val raschTheta: Double?,
    val raschSe: Double?,
    val raschLevelUz: String,
    val overallRatingScore: Double,
    val currentMonthPaid: Double,
    val currentMonthDue: Double,
    val currentMonthDebt: Double,
    val missedQuestionsSummary: List<Pair<String, Int>>
)

data class DashboardSummary(
    val totalStudents: Int = 0,
    val totalTests: Int = 0,
    val averageTestScore: Double = 0.0,
    val todayAttendancePercent: Double = 0.0,
    val completedHomeworkPercent: Double = 0.0,
    val averageOverallRating: Double = 0.0,
    val totalDebtAmount: Double = 0.0,
    val unreadNotifications: Int = 0
)

data class RaschPersonMetric(
    val studentId: String,
    val studentName: String,
    val rawScore: Int,
    val totalItems: Int,
    val theta: Double,
    val standardError: Double,
    val infitMnsq: Double,
    val outfitMnsq: Double,
    val abilityLevelUz: String,
    val extremeScore: Boolean
)

data class RaschItemMetric(
    val questionIndex: Int,
    val questionText: String,
    val anchorId: String,
    val correctRatio: Double,
    val difficulty: Double,
    val standardError: Double,
    val infitMnsq: Double,
    val outfitMnsq: Double,
    val fitStatusUz: String,
    val isAnchored: Boolean
)

data class RaschAnalysisResult(
    val testId: String,
    val testTitle: String,
    val isReliable: Boolean,
    val isCalibratedOnCommonScale: Boolean,
    val warnings: List<String>,
    val persons: List<RaschPersonMetric>,
    val items: List<RaschItemMetric>,
    val iterationsUsed: Int
)

data class OmrQuestionDetection(
    val questionIndex: Int,
    val detectedOption: String?,
    val optionConfidences: Map<String, Float>,
    val uncertain: Boolean,
    val reasonUz: String
)

data class OmrScanResult(
    val detections: List<OmrQuestionDetection>,
    val uncertainCount: Int,
    val previewSummaryUz: String
)

data class TeacherKpiSummary(
    val teacher: TeacherRecord,
    val groupCount: Int,
    val studentCount: Int,
    val averageTestPercent: Double,
    val attendancePercent: Double,
    val collectedRevenue: Double,
    val debtAmount: Double,
    val calculatedSalary: Double,
    val isClaimed: Boolean
)
