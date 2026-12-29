package fr.sevenskies.screenguard.enforcement

/**
 * Foreground enforcement after permission, tracking, screen and keyguard gates.
 * A known global lock remains enforceable even when collection is stale.
 * Individual group decisions still require current usage.
 */
object ForegroundBlockPolicy {
    fun collectionAllowsEvaluation(fresh: Boolean, mode: EnforcementPolicy.Mode): Boolean =
        fresh || mode == EnforcementPolicy.Mode.LOCK

    fun shouldBlock(essential: Boolean, mode: EnforcementPolicy.Mode,
                    testLocked: Boolean, appBlocked: Boolean): Boolean =
        !essential && (mode == EnforcementPolicy.Mode.LOCK || testLocked || appBlocked)
}
