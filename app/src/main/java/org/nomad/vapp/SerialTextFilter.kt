// SPDX-License-Identifier: GPL-2.0-only
// Copyright (C) 2026 denartes

package org.nomad.vapp

internal class SerialTextFilter {
    private enum class State { TEXT, ESCAPE, CSI, OSC, OSC_ESCAPE }
    private var state = State.TEXT
    private var sequenceLength = 0

    fun accept(text: String): String = buildString {
        for (char in text) {
            when (state) {
                State.TEXT -> if (char == '\u001b') {
                    state = State.ESCAPE
                    sequenceLength = 0
                } else if (char >= ' ' || char == '\n' || char == '\r' || char == '\t') {
                    append(char)
                }
                State.ESCAPE -> state = when (char) {
                    '[' -> State.CSI
                    ']' -> State.OSC
                    else -> State.TEXT
                }
                State.CSI -> if (char in '@'..'~' || ++sequenceLength > MAX_SEQUENCE) {
                    state = State.TEXT
                }
                State.OSC -> when {
                    char == '\u0007' || ++sequenceLength > MAX_SEQUENCE -> state = State.TEXT
                    char == '\u001b' -> state = State.OSC_ESCAPE
                }
                State.OSC_ESCAPE -> state = if (char == '\\') State.TEXT else State.OSC
            }
        }
    }

    companion object {
        private const val MAX_SEQUENCE = 4096
    }
}
