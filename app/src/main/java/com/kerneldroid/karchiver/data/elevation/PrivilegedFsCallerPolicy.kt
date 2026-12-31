package com.kerneldroid.karchiver.data.elevation

/**
 * The launcher's package Context establishes the application owner. The
 * process UID is the elevated actor, not proof of application ownership.
 */
internal object PrivilegedFsCallerPolicy {
    private const val ROOT_UID = 0
    private const val SHELL_UID = 2000
    private const val FIRST_APPLICATION_UID = 10_000

    fun allowsOwner(ownerUid: Int?, callingUid: Int): Boolean =
        ownerUid != null && ownerUid >= FIRST_APPLICATION_UID && callingUid == ownerUid

    /**
     * Both supported UserService managers send the reserved destroy transaction
     * from the same root/shell UID as the service they launched. Permit that
     * lifecycle action only; never treat the manager UID as a filesystem caller.
     * This also lets the manager dispose of an uninitialized legacy instance.
     */
    fun allowsDestroy(ownerUid: Int?, callingUid: Int, serviceUid: Int): Boolean =
        allowsOwner(ownerUid, callingUid) ||
            (callingUid == serviceUid && (serviceUid == ROOT_UID || serviceUid == SHELL_UID))
}
