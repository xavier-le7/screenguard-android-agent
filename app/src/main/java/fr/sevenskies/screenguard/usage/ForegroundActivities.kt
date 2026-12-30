package fr.sevenskies.screenguard.usage

/**
 * Android emits resume/pause per activity, not per package. Track identities
 * in resume order; only the most recently resumed activity earns screen time.
 * This intentionally remains single-foreground accounting, not multi-window
 * cumulative time. Class identity cannot distinguish two instances of one class.
 */
class ForegroundActivities(initial: List<Activity> = emptyList()) {
    data class Activity(val packageName: String, val className: String?)
    private val active = initial.takeLast(MAX_ACTIVE).toMutableList()
    val packageName: String? get() = active.lastOrNull()?.packageName

    fun resume(pkg: String, cls: String?) {
        if (pkg.isBlank()) return
        val activity = Activity(pkg, cls)
        // A legacy or observed package-only seed must not outlive a real resume.
        active.removeAll { it == activity || (it.packageName == pkg && it.className == null) }
        active.add(activity)
        while (active.size > MAX_ACTIVE) active.removeAt(0)
    }

    fun pause(pkg: String, cls: String?) {
        active.removeAll {
            it.packageName == pkg && (cls == null || it.className == null || it.className == cls)
        }
    }

    /** A fresh window observation may seed the NEXT interval, never historical time. */
    fun observe(pkg: String) {
        if (pkg.isBlank() || packageName == pkg) return
        active.clear()
        active.add(Activity(pkg, null))
    }

    fun clear() = active.clear()
    fun snapshot(): List<Activity> = active.toList()

    companion object { private const val MAX_ACTIVE = 32 }
}
