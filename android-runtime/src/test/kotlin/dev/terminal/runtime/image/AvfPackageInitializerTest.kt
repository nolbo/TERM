package dev.terminal.runtime.image

import org.junit.Assert.*
import org.junit.Test

class AvfPackageInitializerTest {
    @Test fun recognizesPackageManagerNetworkFailures() {
        assertTrue(isGuestNetworkFailure("Err:2 https://deb.debian.org/debian trixie InRelease\n  Temporary failure resolving 'deb.debian.org'"))
        assertTrue(isGuestNetworkFailure("error: failed retrieving file 'core.db': Could not resolve host: mirror.archlinuxarm.org"))
        assertTrue(isGuestNetworkFailure("connect: Network is unreachable"))
    }

    @Test fun otherPackageFailuresKeepTheirOwnError() {
        assertFalse(isGuestNetworkFailure(null))
        assertFalse(isGuestNetworkFailure("E: The repository 'x' is not signed."))
        assertFalse(isGuestNetworkFailure("dpkg: error processing package foo (--configure)"))
    }
}
