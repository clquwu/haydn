package chat.haydn.shared

/**
 * Frozen Haydn protocol constants — MUST match `core/haydn-core/src/constants.rs` byte-for-byte.
 * Do not modify after any beta accounts are created.
 */
object HaydnConstants {
    const val IDENTITY_NAMESPACE: String = "chat.haydn.account.v1"

    /** SHA-256("chat.haydn.deployment.beta.v1") */
    const val DEPLOYMENT_BETA_V1_HEX: String =
        "ba3ba07ff2d7a05eb3dc5db259451a82a20d00ac9a3eeed3980d1cef3ec8fb80"

    /** SHA-256("chat.haydn.deployment.local-test.v1") */
    const val DEPLOYMENT_LOCAL_TEST_V1_HEX: String =
        "32044e5067ae91358445c5c24874ee58ab925d492505f52fadaf4667bb7c1129"

    const val EVENT_ENVELOPE_VERSION: Int = 1
    const val MAX_UNRETIRED_SENDS: Int = 4096
    const val RETIRE_SOFT_LIMIT: Int = 3584
    const val MAX_INTRO_TEXT_BYTES: Int = 512
    /** Servers one file can be on. Every version of the app refuses a file that lists more. */
    const val MAX_MEDIA_COPIES: Int = 4
}
