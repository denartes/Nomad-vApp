// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

import org.junit.Assert.assertEquals
import org.junit.Test

class SerialTextFilterTest {
    @Test
    fun removesAnsiSequencesAcrossChunks() {
        val filter = SerialTextFilter()
        assertEquals("hello ", filter.accept("hello \u001b["))
        assertEquals("world", filter.accept("31mworld\u001b[0"))
        assertEquals("!\n", filter.accept("m!\n"))
    }

    @Test
    fun removesTerminalTitleSequencesAcrossChunks() {
        val filter = SerialTextFilter()
        assertEquals("before", filter.accept("before\u001b]0;title"))
        assertEquals("after", filter.accept("\u001b\\after"))
        assertEquals("done", filter.accept("\u001b]0;ignored\u0007done"))
    }
}
