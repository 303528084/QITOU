package app.qitou.bridge

/** All process binding writers share this gate with temporary socket operations. */
internal class NetworkBindingScope<T>(
    private val read: () -> T?,
    private val write: (T?) -> Boolean,
) {
    private val lock = Any()
    fun set(value: T?): Boolean = synchronized(lock) { write(value) }

    fun <R> withoutBinding(action: () -> R): R = synchronized(lock) {
        val previous = read()
        if (previous != null) check(write(null)) { "Cannot temporarily clear process network" }
        val result = try {
            action()
        } catch (error: Throwable) {
            if (previous != null && write(previous) != true) {
                error.addSuppressed(
                    IllegalStateException("Cannot restore process network after failure"),
                )
            }
            throw error
        }
        if (previous != null) check(write(previous)) { "Cannot restore process network" }
        result
    }
}
