package chat.zurill.core

import java.time.DayOfWeek

/** Null means the organization did not advertise an editable setting. */
data class NotificationPolicy(val digests: Boolean?, val day: DayOfWeek?, val emailContent: Boolean?, val encryptedPush: Boolean?) {
    enum class Field { Digests, Day, EmailContent, EncryptedPush }

    companion object {
        // Earlier implementations only redact legacy notifications.
        fun blocksLegacyPush(level: Int) = level in 500..501 || level >= 504
    }

    fun supported(level: Int): NotificationPolicy? {
        val push = encryptedPush.takeIf { level >= 409 }
        if (digests == null && emailContent == null && push == null) return null
        return copy(day = day.takeIf { digests != null }, encryptedPush = push)
    }

    /** A review authorizes exactly one change, with no implicit switch or default. */
    fun change(next: NotificationPolicy): Field? = when {
        this == next -> null
        digests != null && next == copy(digests = !digests) -> Field.Digests
        digests == true && day != null && next.day != null && next == copy(day = next.day) -> Field.Day
        emailContent != null && next == copy(emailContent = !emailContent) -> Field.EmailContent
        encryptedPush != null && next == copy(encryptedPush = !encryptedPush) -> Field.EncryptedPush
        else -> null
    }
}
