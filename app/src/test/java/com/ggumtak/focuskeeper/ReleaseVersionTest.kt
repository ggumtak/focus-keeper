package com.ggumtak.focuskeeper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReleaseVersionTest {
    @Test fun mapsTagsToAndroidVersionCodes() {
        assertEquals(1, releaseCode("v0.0.1"))
        assertEquals(10999, releaseCode("v1.9.99"))
        assertEquals(11000, releaseCode("v1.10.0"))
        assertEquals(2_100_000_000, releaseCode("v210000.0.0"))
    }

    @Test fun rejectsInvalidOrAmbiguousVersions() {
        for (tag in listOf("v0.0.0", "1.2.3", "v01.2.3", "v1.2.3-beta", "v1.2.100",
            "v2.100.0", "v210000.0.1", "v9999999999999.2.3")) {
            assertNull(tag, releaseCode(tag))
        }
    }
}
