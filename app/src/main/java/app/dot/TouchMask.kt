package app.dot

// Dot — touch-mask merging (Phase 1.8 D-pad stick fix).
//
// Each touch control owns its bits; the overlay merges a control's
// new value into the shared touch mask and reports the result up
// only when it actually changes. The merge MUST be computed from
// the CURRENT mask. Phase 1.1–1.7 computed it from the mask value
// captured when the control's pointer-input coroutine first
// launched (pointerInput does not restart when a callback lambda
// changes), so a release computed against the stale mask, saw "no
// change", and never reported the clear — Mario kept walking until
// another button overwrote the mask. This pure merger plus
// rememberUpdatedState at every capture site is the fix; the
// sequence test in TouchMaskTest pins press-then-release clearing.
// Copyright (c) 2026 Dot contributors. All rights reserved.

object TouchMask {

    /**
     * The mask after setting [bits] to [value], or null when that
     * changes nothing (the caller then reports nothing).
     */
    fun merge(current: Int, bits: Int, value: Int): Int? {
        val next = (current and bits.inv()) or (value and bits)
        return if (next != current) next else null
    }
}
