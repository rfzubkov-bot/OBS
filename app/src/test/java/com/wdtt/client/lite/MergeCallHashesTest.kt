package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class MergeCallHashesTest {
    @Test fun handAddedHashesStay() =
        assertEquals(listOf("s1", "s2", "m1"), mergeCallHashes(listOf("s1", "s2"), listOf("s1", "m1"), setOf("s1")))

    @Test fun firstCheckKeepsEverythingAlreadyInProfile() =
        assertEquals(listOf("s1", "m1", "m2"), mergeCallHashes(listOf("s1"), listOf("m1", "m2"), emptySet()))

    @Test fun callDroppedOnServerLeaves() =
        assertEquals(listOf("s2", "m1"), mergeCallHashes(listOf("s2"), listOf("s1", "s2", "m1"), setOf("s1", "s2")))

    @Test fun noDuplicatesAndAtMostSix() =
        assertEquals(listOf("s1", "s2", "s3", "s4", "m1", "m2"),
            mergeCallHashes(listOf("s1", "s2", "s3", "s4"), listOf("s1", "m1", "m2", "m3"), setOf("s1")))
}
