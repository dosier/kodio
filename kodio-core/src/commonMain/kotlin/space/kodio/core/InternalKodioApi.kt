package space.kodio.core

/**
 * Marks declarations that are public only so other Kodio modules can use them.
 *
 * They are not part of the supported API: they can change or disappear in any
 * release without notice. Do not use them outside Kodio.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Internal Kodio API, shared between Kodio modules. It can change without notice."
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class InternalKodioApi
