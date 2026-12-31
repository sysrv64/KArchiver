package com.kerneldroid.karchiver.data.elevation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegedFsCallerPolicyTest {
    @Test
    fun knownOwnerIsTheOnlyFilesystemPrincipal() {
        for (owner in listOf(10_302, 110_302)) {
            assertTrue(PrivilegedFsCallerPolicy.allowsOwner(owner, owner))
            for (other in listOf(0, 1000, 2000, owner + 1, owner + 100_000)) {
                assertFalse(PrivilegedFsCallerPolicy.allowsOwner(owner, other))
            }
        }
    }

    @Test
    fun unknownOwnerNeverAuthorizesFilesystemCalls() {
        for (caller in listOf(0, 1000, 2000, 10_302, 110_302)) {
            assertFalse(PrivilegedFsCallerPolicy.allowsOwner(null, caller))
        }
        for (invalidOwner in listOf(-1, 0, 1000, 2000)) {
            assertFalse(PrivilegedFsCallerPolicy.allowsOwner(invalidOwner, invalidOwner))
        }
    }

    @Test
    fun managerCanOnlyDestroyItsOwnElevatedService() {
        val owner = 10_302
        for (service in listOf(0, 2000)) {
            assertTrue(PrivilegedFsCallerPolicy.allowsDestroy(owner, owner, service))
            assertTrue(PrivilegedFsCallerPolicy.allowsDestroy(owner, service, service))
            assertTrue(PrivilegedFsCallerPolicy.allowsDestroy(null, service, service))
            assertFalse(PrivilegedFsCallerPolicy.allowsOwner(owner, service))
            assertFalse(PrivilegedFsCallerPolicy.allowsDestroy(owner, owner + 1, service))
            assertFalse(PrivilegedFsCallerPolicy.allowsDestroy(null, owner, service))
            assertFalse(PrivilegedFsCallerPolicy.allowsDestroy(owner, if (service == 0) 2000 else 0, service))
        }
        assertFalse(PrivilegedFsCallerPolicy.allowsDestroy(null, owner, owner))
        assertFalse(PrivilegedFsCallerPolicy.allowsDestroy(null, 1000, 1000))
    }
}
