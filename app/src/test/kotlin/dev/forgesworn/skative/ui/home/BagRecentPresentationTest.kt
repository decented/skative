package dev.forgesworn.skative.ui.home

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BagRecentPresentationTest {
    @Test fun `collapse only a whole collection repeat regardless of order`() {
        assertTrue(BagSections.repeatsWholeCollection(listOf("new", "old"), listOf("old", "new")))
    }

    @Test fun `a recent subset leaves the footage row visible`() {
        assertFalse(BagSections.repeatsWholeCollection(listOf("new"), listOf("old", "new")))
    }

    @Test fun `older clips of one variant keep the recent deck distinct`() {
        assertFalse(BagSections.repeatsWholeCollection(listOf("new", "old"), listOf("new")))
    }

    @Test fun `a different face such as a newer bail does not collapse the row`() {
        assertFalse(BagSections.repeatsWholeCollection(listOf("bail"), listOf("landed")))
    }

    @Test fun `empty footage does not become a latest link`() {
        assertFalse(BagSections.repeatsWholeCollection(emptyList(), emptyList()))
    }
}
