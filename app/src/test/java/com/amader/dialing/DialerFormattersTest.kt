package com.amader.dialing

import org.junit.Assert.assertEquals
import org.junit.Test

class DialerFormattersTest {
    @Test fun durationIsStable() { assertEquals("02:05", DialerFormatters.formatDuration(125)) }
    @Test fun groupingNormalizesDigits() { assertEquals(DialerFormatters.groupKey(0,"+880-1743 058661"), DialerFormatters.groupKey(0,"8801743058661")) }
}
